package com.datagent.tool.git;

import com.datagent.persistence.SessionStore.Binding;
import tools.jackson.databind.node.ObjectNode;
import com.datagent.model.Message;
import com.datagent.tool.AgentTool;
import com.datagent.tool.AgentTool.InputError;
import java.io.*;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import tools.jackson.core.io.JsonStringEncoder;
import tools.jackson.databind.JsonNode;

/** 逐次核对部署分支，从固定提交的裸对象库浏览目录并读取原文。 */
@Component
public final class GitRepositoryFiles {
    static final String PATH = "path", OFFSET = "offset", NEXT = "nextOffset";
    static final Map<String, String> PARAMETERS = Map.of(PATH, "相对路径", OFFSET, NEXT);
    private static final int LOCAL_TIMEOUT_SECONDS = 30, MODELING_REMOTE_TIMEOUT_SECONDS = 120;
    private static final String GIT = "git", INIT = "init", BARE = "--bare", FETCH = "fetch", HEADS = "refs/heads/";
    private static final String LS_REMOTE = "ls-remote", HEADS_ONLY = "--heads", END = "--", DEPTH = "--depth=1";
    private static final String NO_TAGS = "--no-tags", FETCH_HEAD = "FETCH_HEAD^{commit}", REV_PARSE = "rev-parse";
    private static final String CHECK_REF = "check-ref-format", REGULAR_MODE = "100", DIRECTORY_MODE = "040000";
    private static final String LITERAL = "--literal-pathspecs", LS_TREE = "ls-tree", ZERO = "-z", CAT_FILE = "cat-file", BLOB = "blob";
    private static final String SHA256 = "SHA-256", SHA1_INIT = "--object-format=sha1", SHA256_INIT = "--object-format=sha256";
    private static final String PROMPT = "GIT_TERMINAL_PROMPT", GCM = "GCM_INTERACTIVE", DISABLED = "0", NEVER = "Never";
    private static final String DOT = ".", PARENT = "..", SLASH = "/", DASH = "-", SPACE = " ", TAB = "\t", EMPTY = "";
    private static final String FILE = "file", DIRECTORY = "directory";
    private static final String HTTP = "http", HTTPS = "https", SSH = "ssh";
    private static final Pattern HASH = Pattern.compile("(?:[a-f0-9]{40}|[a-f0-9]{64})");
    private static final Pattern DRIVE = Pattern.compile("^[a-zA-Z]:");
    private static final Pattern SSH_USER = Pattern.compile("[a-zA-Z0-9_.-]+");
    private static final int METADATA_LIMIT = 64 * 1024, DIRECTORY_PAGE = 50, TEXT_PAGE = 3200;
    /** 目录页总预算，并为 JSON 页外壳、游标以及每项的键、类型和分隔符预留固定字节。 */
    private static final int DIRECTORY_BYTES = 8 * 1024, PAGE_OVERHEAD = 48, ENTRY_OVERHEAD = 32;
    /** 可选的仓库地址白名单，配置后要求与平台来源完全一致。 */
    private final String allowedRepository;
    /** 后端私有的持久化 Git 对象缓存根目录。 */
    private final Path cache;
    /** 最近已经成功拉取并核对的快照。 */
    private Snapshot cached;
    /** 按持久化绑定解析生效部署。 */
    private final GitSourceResolver sources;

    GitRepositoryFiles(@Value("${agent.assets.git.repository:}") String repository,
                       @Value("${agent.assets.git.cache:${java.io.tmpdir}/data-agent-dbt}") Path cache,
                       GitSourceResolver sources) {
        this.allowedRepository = repository;
        this.cache = cache.toAbsolutePath().normalize();
        this.sources = sources;
    }

    /** 只读工具的服务端调用上下文。 */
    public record Scope(/** 会话绑定的环境 ID。 */ UUID environmentId,
                        /** 同一轮调用共享的部署版本。 */ BuildVersion version) implements AgentTool.Context {}

    /** 只在建模会话使用的服务端仓库来源。 */
    public record ModelingScope(Binding binding, ModelingGitRepository repository)
            implements AgentTool.Context {}
    public static final String COMMIT_SHA = "commitSha";

    public static final class BuildVersion {
        /** 本轮首次读取或沿用的资产构建；后续必须继续使用同一部署。 */
        private UUID buildId;

        public UUID buildId() { return buildId; }

        public void verify(UUID observed) {
            if (buildId == null) buildId = observed;
            else if (!buildId.equals(observed)) throw new IllegalStateException("本轮读取期间环境已重新部署，请重新提问");
        }
    }

    static Map<String, Object> schema(Set<String> required) {
        // 分页约定由提示词共享，参数定义只携带类型。
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put(AgentTool.TYPE, AgentTool.OBJECT);
        schema.put(AgentTool.PROPERTIES, Map.of(PATH, Map.of(AgentTool.TYPE, AgentTool.STRING),
                OFFSET, Map.of(AgentTool.TYPE, AgentTool.INTEGER)));
        if (!required.isEmpty()) schema.put(AgentTool.REQUIRED, required);
        schema.put(AgentTool.ADDITIONAL, false);
        return schema;
    }

    static int offset(JsonNode args) {
        int offset = args.path(OFFSET).asInt(0);
        if (args.has(OFFSET) && (!args.get(OFFSET).canConvertToInt() || offset < 0)) {
            throw new InputError("偏移量必须是非负整数");
        }
        return offset;
    }

    Supplier<Message> prepare(AgentTool.Call call, JsonNode args, Function<Snapshot, ?> read) {
        if (call.context() instanceof ModelingScope modeling) return () -> {
            try {
                if (args.path(OFFSET).asInt(0) > 0 && !args.has(COMMIT_SHA))
                    throw new InputError("续读需要上一页的提交号");
                Snapshot snapshot = modeling.repository().snapshot(modeling.binding(), args.path(COMMIT_SHA).asString(null));
                ObjectNode page = call.json().valueToTree(read.apply(snapshot));
                page.put(COMMIT_SHA, snapshot.sha);
                return Message.result(call.request(), call.json().writeValueAsString(page), true);
            } catch (RuntimeException failure) {
                return call.failed(failure.getMessage());
            }
        };
        if (!(call.context() instanceof Scope scope) || scope.environmentId() == null) throw new SecurityException();
        return () -> {
            // 部署变化终止本轮；文件路径错误以可修正的工具回执返回。
            GitSourceResolver.Source source = sources.resolve(scope.environmentId());
            scope.version().verify(source.activeBuildId());
            Snapshot snapshot = open(source);
            try {
                Object page = read.apply(snapshot);
                return Message.result(call.request(), call.json().writeValueAsString(page), true);
            } catch (InputError invalid) {
                return call.failed(invalid.getMessage());
            }
        };
    }

    synchronized Snapshot open(GitSourceResolver.Source source) {
        // 即使已经拉取提交，也要核对平台来源和远端分支的当前精确引用。
        String repository = repositoryFor(source.repository());
        String sha = source.activeCommitSha();
        if (!HASH.matcher(sha).matches()) throw new IllegalStateException("平台未返回有效的生效提交号");
        String ref = HEADS + source.branchName();
        Path objects = cache.resolve(repositoryKey(repository) + DASH + sha.length());
        try {
            Files.createDirectories(objects);
        } catch (IOException failure) {
            throw new IllegalStateException("无法创建 Git 对象缓存目录");
        }
        git(objects, CHECK_REF, ref);
        String observed = git(objects, LS_REMOTE, HEADS_ONLY, END, repository, ref).strip();
        if (observed.isEmpty()) throw new IllegalStateException("Git 远端找不到环境对应的分支");
        if (!observed.equals(sha + TAB + ref)) throw new IllegalStateException("Git 分支与环境生效部署的提交不一致，本次读取已停止");
        if (cached != null && cached.objects.equals(objects) && cached.sha.equals(sha)) return cached;

        // fetch 与分支更新可能并发，校验 FETCH_HEAD 后才发布不可变快照。
        git(objects, INIT, BARE, sha.length() == 64 ? SHA256_INIT : SHA1_INIT);
        git(objects, FETCH, NO_TAGS, DEPTH, END, repository, ref);
        if (!sha.equals(git(objects, REV_PARSE, FETCH_HEAD).strip())) {
            throw new IllegalStateException("拉取期间分支发生变化，请重新核对生效部署");
        }
        cached = new Snapshot(objects, sha);
        return cached;
    }

    record Entry(/** 仓库相对路径。 */ String path, /** file 或 directory。 */ String type) {}
    record DirectoryPage(/** 本页直接子项。 */ List<Entry> entries, /** 下一项偏移，末页为空。 */ Integer nextOffset) {}
    record FilePage(/** 仓库相对文件路径。 */ String path, /** 本页原文。 */ String content,
                    /** 下一页首个 Unicode 码点的偏移，末页为空。 */ Integer nextOffset) {}

    static final class Snapshot {
        /** 当前快照对应的私有对象库。 */
        final Path objects;
        /** 已与远端分支核对的固定提交。 */
        final String sha;

        Snapshot(Path objects, String sha) {
            this.objects = objects;
            this.sha = sha;
        }

        DirectoryPage list(String path, int offset) {
            validate(path, offset);
            boolean root = path.isEmpty() || DOT.equals(path);
            String tree = root ? sha : lookup(path, DIRECTORY);
            String prefix = root ? EMPTY : path + SLASH;
            // 逐条消费 NUL 分隔的直接子项，翻页时只保留当前页；链接和子模块均不可浏览。
            return run(objects, output -> {
                List<Entry> entries = new ArrayList<>();
                int index = 0;
                int bytes = PAGE_OVERHEAD;
                for (TreeItem item; (item = treeItem(output)) != null;) {
                    String child = prefix + item.path;
                    if (item.type == null || !isRelativePath(child)) continue;
                    if (index++ < offset) continue;
                    // 按转义后的完整 UTF-8 路径计费；单个超长条目仍可独占一页。
                    int entryBytes = ENTRY_OVERHEAD + JsonStringEncoder.getInstance().quoteAsUTF8(child).length;
                    if (entries.size() == DIRECTORY_PAGE || !entries.isEmpty() && bytes + entryBytes > DIRECTORY_BYTES) {
                        output.transferTo(OutputStream.nullOutputStream());
                        return new DirectoryPage(entries, offset + entries.size());
                    }
                    entries.add(new Entry(child, item.type));
                    bytes += entryBytes;
                }
                if (offset > index) throw new InputError("目录偏移量超出范围");
                return new DirectoryPage(entries, null);
            }, LS_TREE, ZERO, tree);
        }

        FilePage read(String path, int offset) {
            validate(path, offset);
            if (path.isEmpty() || DOT.equals(path)) throw new InputError("请指定仓库相对文件路径");
            String blob = lookup(path, FILE);
            // 只按对象号读取普通文件；严格解码并保留所有换行、缩进和完整 Unicode 码点。
            return run(objects, output -> textPage(output, path, offset), CAT_FILE, BLOB, blob);
        }

        private String lookup(String path, String type) {
            // 固定提交参数；用户路径仅作为 -- 后的字面路径，并与返回路径逐字核对。
            TreeItem item = run(objects, GitRepositoryFiles::treeItem, LITERAL, LS_TREE, ZERO, sha, END, path);
            if (item == null || !path.equals(item.path) || !type.equals(item.type)) {
                throw new InputError("路径不存在或不是所需类型的仓库条目");
            }
            return item.hash;
        }
    }

    private static FilePage textPage(InputStream output, String path, int offset) throws IOException {
        // 流式验证整份 UTF-8 文件，内存中只保留目标页。代理对跨缓冲区时仍属于同一个码点。
        StringBuilder page = new StringBuilder();
        long count = 0;
        int end = (int) Math.min((long) offset + TEXT_PAGE, Integer.MAX_VALUE);
        try (Reader text = new InputStreamReader(output, StandardCharsets.UTF_8.newDecoder())) {
            char[] buffer = new char[8192];
            for (int size; (size = text.read(buffer)) != -1;) {
                for (int index = 0; index < size; index++) {
                    char value = buffer[index];
                    if (Character.isISOControl(value) && !Character.isWhitespace(value)) throw new InputError("文件包含二进制内容");
                    if (!Character.isLowSurrogate(value)) count++;
                    if (count > offset && count <= end) page.append(value);
                }
            }
        } catch (CharacterCodingException invalid) {
            throw new InputError("文件不是 UTF-8 文本");
        }
        if (offset > count) throw new InputError("文件偏移量超出范围");
        if (end == Integer.MAX_VALUE && count > end) throw new InputError("文件偏移量超过整数上限");
        return new FilePage(path, page.toString(), count > end ? end : null);
    }

    private static void validate(String path, int offset) {
        if (offset < 0) throw new InputError("偏移量必须为非负整数");
        if (!isRelativePath(path)) throw new InputError("请使用仓库相对路径");
    }

    static boolean isRelativePath(String path) {
        if (path == null || path.indexOf('\0') >= 0 || path.indexOf('\\') >= 0 || DRIVE.matcher(path).find()) {
            return false;
        }
        if (path.isEmpty() || DOT.equals(path)) return true;
        // 每段均需明确命名；绝对路径、点目录及回退分量不能参与解析。
        for (String part : path.split(SLASH, -1)) {
            if (part.isEmpty() || DOT.equals(part) || PARENT.equals(part)) return false;
        }
        return true;
    }

    private record TreeItem(/** 条目路径。 */ String path, /** 支持的条目类型。 */ String type,
                            /** 对象库内的不可变对象号。 */ String hash) {}

    private static TreeItem treeItem(InputStream output) throws IOException {
        // ls-tree -z 会原样返回路径中的空格、制表符和换行符。
        ByteArrayOutputStream row = new ByteArrayOutputStream();
        for (int value; (value = output.read()) > 0;) {
            if (row.size() <= METADATA_LIMIT) row.write(value);
        }
        if (row.size() == 0) return null;
        // 无法用工具路径表示的名称不参与分页，避免替换字符意外指向另一个正常文件。
        if (row.size() > METADATA_LIMIT) return new TreeItem(EMPTY, null, EMPTY);
        String record;
        try {
            record = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(row.toByteArray())).toString();
        } catch (CharacterCodingException invalid) {
            return new TreeItem(EMPTY, null, EMPTY);
        }
        int tab = record.indexOf(TAB);
        String[] fields = record.substring(0, tab).split(SPACE);
        String type = DIRECTORY_MODE.equals(fields[0]) ? DIRECTORY : fields[0].startsWith(REGULAR_MODE) ? FILE : null;
        return new TreeItem(record.substring(tab + 1), type, fields[2]);
    }

    String repositoryFor(String remote) {
        // 管理员显式配置时只接受同一地址，也支持受信的本地只读镜像。
        if (!allowedRepository.isBlank()) {
            if (allowedRepository.equals(remote)) return remote;
            throw new IllegalStateException("环境部署仓库与 Data Agent 配置的 Git 仓库不一致");
        }
        // 默认仅采用平台提供的标准网络 URL。认证使用后台凭据，不接受内嵌令牌和密码。
        try {
            URI uri = URI.create(remote);
            String user = uri.getUserInfo();
            boolean network = (HTTP.equalsIgnoreCase(uri.getScheme()) || HTTPS.equalsIgnoreCase(uri.getScheme())) && user == null
                    || SSH.equalsIgnoreCase(uri.getScheme()) && (user == null || SSH_USER.matcher(user).matches());
            if (network && uri.getHost() != null && !uri.getPath().isBlank() && uri.getRawQuery() == null && uri.getRawFragment() == null) {
                return remote;
            }
        } catch (IllegalArgumentException invalid) {
            // 不回显可能包含凭据的平台来源。
        }
        throw new IllegalStateException("环境部署仓库必须使用无密码的 HTTP、HTTPS 或 SSH 地址");
    }

    private static String repositoryKey(String repository) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance(SHA256).digest(repository.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) { throw new AssertionError(impossible); }
    }

    @FunctionalInterface
    private interface GitOutput<T> {
        T read(InputStream output) throws IOException;
    }

    static String git(Path objects, String... args) {
        return git(objects, LOCAL_TIMEOUT_SECONDS, args);
    }

    static String modelingRemote(Path objects, String... args) {
        // 远端协商可能跨多个网络往返，给传输独立的超时预算。
        return git(objects, MODELING_REMOTE_TIMEOUT_SECONDS, args);
    }

    private static String git(Path objects, int seconds, String... args) {
        return run(objects, output -> {
            byte[] metadata = output.readNBytes(METADATA_LIMIT + 1);
            if (metadata.length > METADATA_LIMIT) throw new IOException();
            return new String(metadata, StandardCharsets.UTF_8);
        }, Map.of(), new byte[0], seconds, args);
    }

    static List<String> branches(Path cache, String repository) {
        // 每个任务都会增加一个分支，逐行消费远端引用，避免元数据单对象的 64 KiB 上限。
        return run(cache, stream -> {
            BufferedReader lines = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8));
            return lines.lines().map(line -> line.substring(line.indexOf(TAB) + 1 + HEADS.length())).sorted().toList();
        }, Map.of(), new byte[0], MODELING_REMOTE_TIMEOUT_SECONDS, LS_REMOTE, HEADS_ONLY, END, repository);
    }

    static String command(Path objects, Map<String,String> env, byte[] input, String... args) {
        return run(objects, stream -> {
            byte[] bytes = stream.readNBytes(4 * 1024 * 1024 + 1);
            if (bytes.length > 4 * 1024 * 1024) throw new InputError("单次编辑的文件超过 4 MiB");
            return StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString();
        }, env, input, LOCAL_TIMEOUT_SECONDS, args);
    }

    private static <T> T run(Path objects, GitOutput<T> reader, String... args) {
        return run(objects, reader, Map.of(), new byte[0], LOCAL_TIMEOUT_SECONDS, args);
    }

    private static <T> T run(Path objects, GitOutput<T> reader, Map<String,String> env, byte[] input, int seconds, String... args) {
        // Git 直接接收参数，禁止交互式提示。标准错误可能含地址或路径，不能出现在工具回执中。
        List<String> command = new ArrayList<>(List.of(GIT));
        command.addAll(List.of(args));
        ProcessBuilder builder = new ProcessBuilder(command).directory(objects.toFile()).redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().putAll(env);
        builder.environment().put(PROMPT, DISABLED);
        builder.environment().put(GCM, NEVER);
        try {
            Process process = builder.start();
            try {
                FutureTask<Void> writer = new FutureTask<>(() -> {
                    try (OutputStream stream = process.getOutputStream()) { stream.write(input); }
                    return null;
                });
                Thread.startVirtualThread(writer);
                FutureTask<T> output = new FutureTask<>(() -> {
                    try (InputStream stream = new BufferedInputStream(process.getInputStream())) { return reader.read(stream); }
                });
                Thread.startVirtualThread(output);
                writer.get(seconds, TimeUnit.SECONDS);
                T result = output.get(seconds, TimeUnit.SECONDS);
                if (!process.waitFor(seconds, TimeUnit.SECONDS) || process.exitValue() != 0) throw new IOException();
                return result;
            } finally {
                // 超时或提前失败时结束仍占用缓存或凭据助手的进程。
                if (process.isAlive()) {
                    process.descendants().forEach(ProcessHandle::destroyForcibly);
                    process.destroyForcibly();
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Git 对象读取已中断");
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof InputError invalid) throw invalid;
            throw new IllegalStateException("无法读取 Git 对象");
        } catch (IOException | TimeoutException failure) {
            throw new IllegalStateException("Git 操作未完成，请核对网络、仓库权限和缓存目录");
        }
    }
}
