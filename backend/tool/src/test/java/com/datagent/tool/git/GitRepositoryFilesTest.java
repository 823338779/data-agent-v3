package com.datagent.tool.git;

import com.datagent.tool.ToolInputException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.mock;

class GitRepositoryFilesTest {
    private static final String MAIN = "main", REMOTE = "remote", CACHE = "cache", DOCS = "docs";
    private static final String FILE = "docs/-[schema].txt", CONTENT = "原样保留🌱\r\n  models: [\n";
    private static final String IGNORE = ".dbtignore", BINARY = "data.bin", LINK = "shortcut", DIR = "directory";
    private static final String DOT = ".", EMPTY = "", ORDINARY = "file", GIT = "git", CHANGE_DIR = "-C";
    /** 每个测试独享临时远端和对象缓存。 */
    @TempDir Path work;
    /** 测试环境部署使用的仓库目录。 */
    private Path repo;
    /** 只允许读取上述仓库的对象读取器。 */
    private GitRepositoryFiles reader;

    @BeforeEach void createRepository() throws Exception {
        // 固定分支和换行设置，让断言针对实际提交的原文。
        repo = Files.createDirectory(work.resolve(REMOTE));
        git("init", "-b", MAIN);
        git("config", "core.autocrlf", "false");
        git("config", "user.name", "Test");
        git("config", "user.email", "test@example.invalid");
        reader = new GitRepositoryFiles(repo.toString(), work.resolve(CACHE), mock(GitSourceResolver.class));
    }

    @Test void listsDirectChildrenAndReadsLiteralTextWithoutProjectLayoutOrIgnoreRules() throws Exception {
        Files.createDirectory(repo.resolve(DOCS));
        Files.writeString(repo.resolve(IGNORE), "docs/\n");
        Files.writeString(repo.resolve(FILE), CONTENT);
        GitRepositoryFiles.Snapshot files = reader.open(commit());

        // 根目录只列一层。忽略规则、文件扩展名和正文语法均不限制浏览。
        List<GitRepositoryFiles.Entry> root = List.of(new GitRepositoryFiles.Entry(IGNORE, ORDINARY),
                new GitRepositoryFiles.Entry(DOCS, DIR));
        assertThat(files.list(EMPTY, 0).entries()).isEqualTo(root);
        assertThat(files.list(DOT, 0).entries()).isEqualTo(root);
        assertThat(files.list(DOCS, 0).entries()).containsExactly(new GitRepositoryFiles.Entry(FILE, ORDINARY));
        assertThat(files.read(FILE, 0)).isEqualTo(new GitRepositoryFiles.FilePage(FILE, CONTENT, null));
    }

    @Test void pagesDirectoryAndUnicodeTextWithoutSkippingOrRepeatingContent() throws Exception {
        // 目录和正文均超过一页；跨页的中文和补充平面字符必须能无损拼回。
        Files.createDirectory(repo.resolve(DOCS));
        List<String> expected = new ArrayList<>();
        String namePrefix = "文🌱".repeat(30);
        for (int index = 0; index < 100; index++) {
            String path = "docs/%s-%03d".formatted(namePrefix, index);
            Files.writeString(repo.resolve(path), EMPTY);
            expected.add(path);
        }
        String content = "汉🌱abc".repeat(2401);
        Files.writeString(repo.resolve(IGNORE), content);
        GitRepositoryFiles.Snapshot files = reader.open(commit());
        GitRepositoryFiles.DirectoryPage directory = files.list(DOCS, 0);
        assertThat(directory.nextOffset()).isPositive();
        List<String> paths = new ArrayList<>();
        ObjectMapper json = new ObjectMapper();
        while (true) {
            assertThat(json.writeValueAsBytes(directory).length).isLessThanOrEqualTo(8 * 1024);
            directory.entries().forEach(entry -> paths.add(entry.path()));
            if (directory.nextOffset() == null) break;
            assertThat(directory.nextOffset()).isEqualTo(paths.size());
            directory = files.list(DOCS, directory.nextOffset());
        }
        assertThat(paths).containsExactlyElementsOf(expected);

        // 游标按 Unicode 码点计数，调用方可以按原样传回。
        GitRepositoryFiles.FilePage page = files.read(IGNORE, 0);
        assertThat(page.nextOffset()).isPositive();
        StringBuilder result = new StringBuilder();
        while (true) {
            result.append(page.content());
            if (page.nextOffset() == null) break;
            assertThat(page.nextOffset()).isEqualTo(result.codePointCount(0, result.length()));
            page = files.read(IGNORE, page.nextOffset());
        }
        assertThat(result.toString()).isEqualTo(content);
    }

    @Test void listsOnlyPathsAcceptedByTheReader() throws Exception {
        // 直接构造 Git 树，避免依赖宿主文件系统能否创建包含反斜杠或盘符的名称。
        Files.writeString(repo.resolve(IGNORE), CONTENT);
        commit();
        String blob = git("rev-parse", "HEAD:" + IGNORE);
        StringBuilder rows = new StringBuilder();
        for (String path : List.of(IGNORE, "bad\\name", "C:drive")) {
            rows.append("100644 blob ").append(blob).append('\t').append(path).append('\0');
        }
        String tree = gitInput(rows.toString(), "mktree", "-z");
        git("update-ref", "refs/heads/main", git("commit-tree", tree, "-m", "paths"));
        GitRepositoryFiles.DirectoryPage page = reader.open(source()).list(DOT, 0);
        assertThat(page.entries()).containsExactly(new GitRepositoryFiles.Entry(IGNORE, ORDINARY));
        assertThat(page.nextOffset()).isNull();
    }

    @Test void rejectsUnsupportedObjectsPathsAndOffsetsWithoutFollowingLinks() throws Exception {
        Files.createDirectory(repo.resolve(DOCS));
        Files.writeString(repo.resolve(FILE), CONTENT);
        Files.write(repo.resolve(BINARY), new byte[]{(byte) 0xff, (byte) 0xfe});
        git("add", DOT);
        // 直接在索引中写入符号链接，即使 Windows 未启用工作区符号链接也能覆盖该模式。
        String blob = git("rev-parse", ":" + FILE);
        git("update-index", "--add", "--cacheinfo", "120000," + blob + "," + LINK);
        git("commit", "-m", "link");
        GitRepositoryFiles.Snapshot files = reader.open(source());

        // 路径表达式必须精确指向提交中的普通文件，错误参数可由模型在下一次调用修正。
        for (String invalid : List.of("/outside", "C:/outside", "../outside", "docs/../" + FILE, "docs/", BINARY,
                LINK, DOCS, ".", "missing", ":(glob)**", "docs/*.txt", "HEAD:" + FILE, "docs\\file")) {
            assertThatThrownBy(() -> files.read(invalid, 0)).isInstanceOf(ToolInputException.class);
        }
        assertThatThrownBy(() -> files.list(FILE, 0)).isInstanceOf(ToolInputException.class);
        assertThatThrownBy(() -> files.list(DOT, -1)).isInstanceOf(ToolInputException.class);
        assertThatThrownBy(() -> files.read(FILE, Integer.MAX_VALUE)).isInstanceOf(ToolInputException.class);
    }

    @Test void readsEndOfLargeTextFileByCodePointOffset() throws Exception {
        // 单个文件可超过原索引器的 2 MiB，调用方仍可独立读取其末页。
        int prefixLength = 750_000;
        Files.writeString(repo.resolve(IGNORE), "🌱".repeat(prefixLength) + CONTENT);
        GitRepositoryFiles.Snapshot files = reader.open(commit());
        assertThat(files.read(IGNORE, prefixLength)).isEqualTo(new GitRepositoryFiles.FilePage(IGNORE, CONTENT, null));
    }

    @Test void rechecksConfiguredRepositoryAndRemoteBranchEvenAfterOpeningSameCommit() throws Exception {
        Files.writeString(repo.resolve(IGNORE), CONTENT);
        GitSourceResolver.Source deployed = commit();
        GitRepositoryFiles.Snapshot pinned = reader.open(deployed);
        assertThatThrownBy(() -> reader.open(new GitSourceResolver.Source(CACHE, MAIN,
                deployed.activeCommitSha(), deployed.activeBuildId()))).isInstanceOf(IllegalStateException.class);

        // 分支推进后缓存快照仍绑定原文，重新打开则必须与新的远端分支头核对。
        Files.writeString(repo.resolve(IGNORE), MAIN);
        GitSourceResolver.Source newer = commit();
        assertThatThrownBy(() -> reader.open(deployed)).hasMessageContaining("生效部署");
        assertThat(reader.open(newer).read(IGNORE, 0).content()).isEqualTo(MAIN);
        assertThat(pinned.read(IGNORE, 0).content()).isEqualTo(CONTENT);
    }

    @Test void usesNetworkRepositoryFromPlatformWhenNoRepositoryOverrideIsConfigured() {
        // 无需访问网络即可验证来源选择，SSH 用户名可用，凭据、远端助手和本地路径不可用。
        GitRepositoryFiles platformReader = new GitRepositoryFiles(EMPTY, work.resolve(CACHE), mock(GitSourceResolver.class));
        for (String remote : List.of("http://example.invalid/a.git", "https://example.invalid/a.git",
                "ssh://git@example.invalid:2222/group/a.git")) {
            assertThat(platformReader.repositoryFor(remote)).isEqualTo(remote);
        }
        for (String invalid : List.of(repo.toString(), "file:///tmp/a", "ext::git", "git@example.invalid:a",
                "http://token@example.invalid/a", "https://token@example.invalid/a", "ssh://git:pass@example.invalid/a",
                "https://example.invalid/a?token=x", "ssh://example.invalid/a#ref")) {
            assertThatThrownBy(() -> platformReader.repositoryFor(invalid)).isInstanceOf(IllegalStateException.class);
        }
    }

    private GitSourceResolver.Source commit() throws Exception {
        git("add", DOT);
        git("commit", "-m", "assets");
        return source();
    }

    private GitSourceResolver.Source source() throws Exception {
        return new GitSourceResolver.Source(repo.toString(), MAIN, git("rev-parse", "HEAD"), UUID.randomUUID());
    }

    private String git(String... arguments) throws Exception {
        return gitInput(EMPTY, arguments);
    }

    private String gitInput(String input, String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of(GIT, CHANGE_DIR, repo.toString()));
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        try (java.io.OutputStream stream = process.getOutputStream()) { stream.write(input.getBytes(StandardCharsets.UTF_8)); }
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor()).as(output).isZero();
        return output.strip();
    }
}
