package dev.tool.git;

import org.springframework.ai.tool.annotation.ToolParam;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.io.IOException;
import java.util.*;
import org.yaml.snakeyaml.*;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import static dev.tool.git.GitRepositoryFiles.command;

/** 在版本固定的 Git tree 上编辑 YAML，用隔离索引生成可重复的单父提交。 */
public final class ModelFileEdits {
    static final String CREATE = "create", REPLACE = "replace", PREFIX = "models/", YML = ".yml", YAML = ".yaml";
    private static final String NORMAL = "100644", EXEC = "100755", DIR = "040000",
            LS = "ls-tree", END = "--", SEP = "/", INDEX = "GIT_INDEX_FILE", READ_TREE = "read-tree",
            WRITE_TREE = "write-tree", CAT = "cat-file", BLOB = "blob", HASH = "hash-object",
            AUTHOR = "React Agent Chat", EMAIL = "react-agent-chat@localhost", TREE_SUFFIX = "^{tree}";
    private static final String LITERAL = "--literal-pathspecs", ZERO = "-z", WRITE_OBJECT = "-w", STDIN = "--stdin",
            UPDATE_INDEX = "update-index", ADD = "--add", CACHE_INFO = "--cacheinfo", COMMIT_TREE = "commit-tree",
            PARENT = "-p", MESSAGE = "-m", COMMIT_PREFIX = "编辑 dbt 模型 ", INDEX_PREFIX = "index-", REV_PATH = ":";
    private static final String AUTHOR_NAME = "GIT_AUTHOR_NAME", COMMITTER_NAME = "GIT_COMMITTER_NAME",
            AUTHOR_EMAIL = "GIT_AUTHOR_EMAIL", COMMITTER_EMAIL = "GIT_COMMITTER_EMAIL",
            AUTHOR_DATE = "GIT_AUTHOR_DATE", COMMITTER_DATE = "GIT_COMMITTER_DATE";
    private ModelFileEdits() {}

    /** 新建提供完整原文；局部替换提供唯一匹配的旧片段。 */
    public record Change(String op, String path, @ToolParam(required = false) String content,
                         @ToolParam(required = false) String oldText, @ToolParam(required = false) String newText) {}
    /** sha 与父版本相同时 paths 为空。 */
    public record Candidate(String commitSha, List<String> paths) {}
    /** 保留原模式与内容，以识别撤销到原值的多次替换。 */
    private record File(String mode, String original, String text) {}

    public static Candidate prepare(GitRepositoryFiles.Snapshot snapshot, List<Change> changes, String stamp, String operation) {
        if (changes == null || changes.isEmpty()) throw new IllegalArgumentException("未提供文件变更");
        Map<String, File> files = new LinkedHashMap<>();
        for (Change change : changes) {
            if (change == null) throw new IllegalArgumentException("变更项不能为空");
            String path = change.path();
            if (!GitRepositoryFiles.isRelativePath(path) || !path.startsWith(PREFIX) || !(path.endsWith(YML) || path.endsWith(YAML)))
                throw new IllegalArgumentException("仅允许编辑 models 下的 YAML 文件");
            File file = files.computeIfAbsent(path, key -> load(snapshot, key));
            files.put(path, new File(file.mode(), file.original(), apply(change, file.text())));
        }
        // 只验证最终文本，允许同一文件经过多个替换才构成完整 YAML。
        files.entrySet().removeIf(entry -> Objects.equals(entry.getValue().original(), entry.getValue().text()));
        if (files.isEmpty()) return new Candidate(snapshot.sha, List.of());
        LoaderOptions options = new LoaderOptions();
        options.setAllowDuplicateKeys(false);
        for (Map.Entry<String, File> entry : files.entrySet()) {
            try { new Yaml(new SafeConstructor(options)).load(entry.getValue().text()); }
            catch (RuntimeException invalid) { throw new IllegalArgumentException("YAML 解析失败：" + entry.getKey()); }
        }
        return commit(snapshot, files, stamp, operation);
    }

    private static String apply(Change change, String text) {
        if (CREATE.equals(change.op()) && change.content()!=null && change.oldText()==null && change.newText()==null) {
            if (text != null) throw new IllegalArgumentException("目标文件已存在：" + change.path());
            return change.content();
        }
        if (!REPLACE.equals(change.op()) || change.content()!=null || change.oldText()==null || change.oldText().isEmpty()
                || change.newText()==null || text == null) throw new IllegalArgumentException("替换参数或文件无效：" + change.path());
        int at = text.indexOf(change.oldText());
        if (at < 0 || at != text.lastIndexOf(change.oldText())) throw new IllegalArgumentException("旧片段必须唯一匹配：" + change.path());
        return text.substring(0, at) + change.newText() + text.substring(at + change.oldText().length());
    }

    private static File load(GitRepositoryFiles.Snapshot snapshot, String path) {
        // 逐级检查 Git 模式；写入索引不会遍历宿主文件系统上的链接。
        StringBuilder prefix = new StringBuilder();
        for (String part : path.split(SEP)) {
            if (!prefix.isEmpty()) prefix.append(SEP);
            prefix.append(part);
            String entry = GitRepositoryFiles.git(snapshot.objects, LITERAL, LS, ZERO, snapshot.sha, END, prefix.toString());
            if (entry.isEmpty()) return new File(NORMAL, null, null);
            String mode = entry.substring(0,6);
            if (prefix.length() != path.length()) {
                if (!DIR.equals(mode)) throw new IllegalArgumentException("父路径不是普通目录：" + prefix);
                continue;
            }
            if (!NORMAL.equals(mode) && !EXEC.equals(mode)) throw new IllegalArgumentException("目标不是普通文件：" + path);
            String text = command(snapshot.objects, Map.of(), new byte[0], CAT, BLOB, snapshot.sha + REV_PATH + path);
            return new File(mode, text, text);
        }
        throw new IllegalArgumentException("文件路径无效");
    }

    private static Candidate commit(GitRepositoryFiles.Snapshot snapshot, Map<String, File> files, String stamp, String operation) {
        Path index = snapshot.objects.resolve(INDEX_PREFIX + UUID.randomUUID());
        Map<String, String> env = Map.of(INDEX, index.toString(), AUTHOR_NAME, AUTHOR, COMMITTER_NAME, AUTHOR,
                AUTHOR_EMAIL, EMAIL, COMMITTER_EMAIL, EMAIL, AUTHOR_DATE, stamp, COMMITTER_DATE, stamp);
        byte[] none = new byte[0];
        try {
            command(snapshot.objects, env, none, READ_TREE, snapshot.sha + TREE_SUFFIX);
            for (Map.Entry<String, File> entry : files.entrySet()) {
                File file = entry.getValue();
                String blob = command(snapshot.objects, env, file.text().getBytes(StandardCharsets.UTF_8), HASH, WRITE_OBJECT, STDIN).strip();
                command(snapshot.objects, env, none, UPDATE_INDEX, ADD, CACHE_INFO, file.mode(), blob, entry.getKey());
            }
            String tree = command(snapshot.objects, env, none, WRITE_TREE).strip();
            String sha = command(snapshot.objects, env, none, COMMIT_TREE, tree, PARENT, snapshot.sha, MESSAGE, COMMIT_PREFIX + operation).strip();
            return new Candidate(sha, List.copyOf(files.keySet()));
        } finally {
            try { Files.deleteIfExists(index); }
            catch (IOException failure) { throw new IllegalStateException("无法清理本次 Git 索引", failure); }
        }
    }
}
