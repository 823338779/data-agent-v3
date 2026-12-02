package dev.tool.git;

import java.io.*;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.Pattern;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import com.fasterxml.jackson.core.io.JsonStringEncoder;

/** 使用服务端配置的专用分支，在裸对象库中读取与编辑固定提交。 */
@Component
public final class GitRepositoryFiles {
    private static final int LOCAL_TIMEOUT_SECONDS = 30, MODELING_REMOTE_TIMEOUT_SECONDS = 120;
    private static final String GIT = "git", INIT = "init", BARE = "--bare", FETCH = "fetch", HEADS = "refs/heads/";
    private static final String LS_REMOTE = "ls-remote", HEADS_ONLY = "--heads", END = "--";
    private static final String NO_TAGS = "--no-tags", FETCH_HEAD = "FETCH_HEAD^{commit}", REV_PARSE = "rev-parse";
    private static final String CHECK_REF = "check-ref-format", REGULAR_MODE = "100", DIRECTORY_MODE = "040000";
    private static final String LITERAL = "--literal-pathspecs", LS_TREE = "ls-tree", ZERO = "-z", CAT_FILE = "cat-file", BLOB = "blob";
    private static final String SHA256 = "SHA-256", SHA1_INIT = "--object-format=sha1", SHA256_INIT = "--object-format=sha256";
    private static final String PROMPT = "GIT_TERMINAL_PROMPT", GCM = "GCM_INTERACTIVE", DISABLED = "0", NEVER = "Never";
    private static final String DOT = ".", PARENT = "..", SLASH = "/", DASH = "-", SPACE = " ", TAB = "\t", EMPTY = "";
    private static final String FILE = "file", DIRECTORY = "directory";
    private static final Pattern HASH = Pattern.compile("(?:[a-f0-9]{40}|[a-f0-9]{64})");
    private static final Pattern DRIVE = Pattern.compile("^[a-zA-Z]:");
    private static final int METADATA_LIMIT = 64 * 1024, DIRECTORY_PAGE = 50, TEXT_PAGE = 3200;
    /** 目录页总预算，并为 JSON 页外壳、游标以及每项的键、类型和分隔符预留固定字节。 */
    private static final int DIRECTORY_BYTES = 8 * 1024, PAGE_OVERHEAD = 48, ENTRY_OVERHEAD = 32;
    private final String repository;
    private final String branch;
    private final Path cache;

    GitRepositoryFiles(@Value("${chat.git.repository}") String repository,
                       @Value("${chat.git.branch}") String branch,
                       @Value("${chat.git.cache}") Path cache) {
        this.repository = repository;
        this.branch = branch;
        this.cache = cache.toAbsolutePath().normalize();
    }

    synchronized Snapshot snapshot(String commitSha, int offset) {
        if (repository.isBlank() || branch.isBlank()) {
            throw new IllegalStateException("请在启动时配置 Git 仓库和专用分支");
        }
        if (offset > 0 && commitSha == null) throw new IllegalArgumentException("续读需要上一页的 commitSha");
        if (commitSha != null && !HASH.matcher(commitSha).matches()) throw new IllegalArgumentException("提交号格式无效");
        String ref = HEADS + branch;
        try {
            Files.createDirectories(cache);
            git(cache, CHECK_REF, ref);
            String observed = modelingRemote(cache, LS_REMOTE, HEADS_ONLY, END, repository, ref).strip();
            String[] fields = observed.split(TAB, 2);
            if (fields.length != 2 || !ref.equals(fields[1]) || !HASH.matcher(fields[0]).matches()) {
                throw new IllegalStateException("找不到配置的 Git 分支");
            }
            Path objects = cache.resolve(repositoryKey(repository) + DASH + fields[0].length());
            Files.createDirectories(objects);
            git(objects, INIT, BARE, fields[0].length() == 64 ? SHA256_INIT : SHA1_INIT);
            modelingRemote(objects, FETCH, NO_TAGS, END, repository, ref);
            String head = git(objects, REV_PARSE, FETCH_HEAD).strip();
            if (!fields[0].equals(head)) throw new IllegalStateException("拉取期间分支发生变化，请重新读取");
            if (commitSha == null || head.equals(commitSha)) return new Snapshot(objects, head);
            // 只公开专用分支历史中可达的提交，允许在分支前进后继续读取原页。
            try {
                git(objects, "merge-base", "--is-ancestor", commitSha, head);
            } catch (IllegalStateException outsideBranch) {
                throw new IllegalArgumentException("指定提交不在专用分支历史中");
            }
            return new Snapshot(objects, commitSha);
        } catch (IOException failure) {
            throw new IllegalStateException("无法创建 Git 对象缓存");
        }
    }

    ModelFileEdits.Candidate edit(String expectedSha, List<ModelFileEdits.Change> changes) {
        if (expectedSha == null || !HASH.matcher(expectedSha).matches()) {
            throw new IllegalArgumentException("expectedSha 必须是读取到的完整提交号");
        }
        Snapshot current = snapshot(null, 0);
        if (!current.sha.equals(expectedSha)) throw new IllegalArgumentException("分支已变化，请重新读取当前提交");
        ModelFileEdits.Candidate next = ModelFileEdits.prepare(current, changes,
                java.time.Instant.now().toString(), UUID.randomUUID().toString());
        if (!expectedSha.equals(next.commitSha())) {
            String ref = HEADS + branch;
            // 远端原子比较旧 SHA，只更新管理员配置的分支。
            try {
                modelingRemote(current.objects, "push", "--force-with-lease=" + ref + ":" + expectedSha,
                        END, repository, next.commitSha() + ":" + ref);
            } catch (IllegalStateException failed) {
                throw new IllegalStateException("推送未确认，请重新读取专用分支并核对改动。");
            }
        }
        return next;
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
            validate(path, BigInteger.valueOf(offset), false);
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
                if (offset > index) throw new IllegalArgumentException("目录偏移量超出范围");
                return new DirectoryPage(entries, null);
            }, LS_TREE, ZERO, tree);
        }

        FilePage read(String path, int offset) {
            validate(path, BigInteger.valueOf(offset), true);
            String blob = lookup(path, FILE);
            // 只按对象号读取普通文件；严格解码并保留所有换行、缩进和完整 Unicode 码点。
            return run(objects, output -> textPage(output, path, offset), CAT_FILE, BLOB, blob);
        }

        private String lookup(String path, String type) {
            // 固定提交参数；用户路径仅作为 -- 后的字面路径，并与返回路径逐字核对。
            TreeItem item = run(objects, GitRepositoryFiles::treeItem, LITERAL, LS_TREE, ZERO, sha, END, path);
            if (item == null || !path.equals(item.path) || !type.equals(item.type)) {
                throw new IllegalArgumentException("路径不存在或不是所需类型的仓库条目");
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
                    if (Character.isISOControl(value) && !Character.isWhitespace(value)) throw new IllegalArgumentException("文件包含二进制内容");
                    if (!Character.isLowSurrogate(value)) count++;
                    if (count > offset && count <= end) page.append(value);
                }
            }
        } catch (CharacterCodingException invalid) {
            throw new IllegalArgumentException("文件不是 UTF-8 文本");
        }
        if (offset > count) throw new IllegalArgumentException("文件偏移量超出范围");
        if (end == Integer.MAX_VALUE && count > end) throw new IllegalArgumentException("文件偏移量超过整数上限");
        return new FilePage(path, page.toString(), count > end ? end : null);
    }

    static int validate(String path, BigInteger offset, boolean file) {
        // 直接读取快照与工具调用共用校验，省略游标代表第一页。
        if (offset != null && (offset.signum() < 0 || offset.bitLength() > Integer.SIZE - 1)) throw new IllegalArgumentException("偏移量必须为非负整数");
        if (!isRelativePath(path)) throw new IllegalArgumentException("请使用仓库相对路径");
        if (file && (path.isEmpty() || DOT.equals(path))) throw new IllegalArgumentException("请指定仓库相对文件路径");
        return offset == null ? 0 : offset.intValue();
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

    static String command(Path objects, Map<String,String> env, byte[] input, String... args) {
        return run(objects, stream -> {
            byte[] bytes = stream.readNBytes(4 * 1024 * 1024 + 1);
            if (bytes.length > 4 * 1024 * 1024) throw new IllegalArgumentException("单次编辑的文件超过 4 MiB");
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
            if (failed.getCause() instanceof IllegalArgumentException invalid) throw invalid;
            throw new IllegalStateException("无法读取 Git 对象");
        } catch (IOException | TimeoutException failure) {
            throw new IllegalStateException("Git 操作未完成，请核对网络、仓库权限和缓存目录");
        }
    }
}
