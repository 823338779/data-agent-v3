package com.datagent.tool.git;

import com.datagent.model.Message;
import com.datagent.tool.AgentTool;
import com.datagent.tool.ToolRegistry;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RepositoryFileToolsTest {
    private static final String PATH = "path", OFFSET = "offset", README = "README.md";
    private static final String LIST = "list_directory", READ = "read_file", CALL = "call";
    private final GitSourceResolver sources = mock(GitSourceResolver.class);
    private final GitRepositoryFiles git = spy(new GitRepositoryFiles("", Path.of("."), sources));
    private final JsonMapper json = JsonMapper.builder().build();
    private final ToolRegistry tools = new ToolRegistry(List.of(new ListDirectoryTool(git), new ReadFileTool(git)), json);
    private final GitRepositoryFiles.Scope scope = new GitRepositoryFiles.Scope(UUID.randomUUID(), new GitRepositoryFiles.BuildVersion());

    @Test void acceptsOnlyRelativeNavigationArguments() {
        assertThat(tools.find(LIST).parameters().keySet()).containsExactlyInAnyOrder(PATH, OFFSET);
        assertThat(tools.find(READ).parameters().keySet()).containsExactlyInAnyOrder(PATH, OFFSET);
        for (String args : List.of("{\"repository\":\"override\"}", "{\"branchName\":\"main\"}",
                "{\"environmentId\":\"another\"}", "{\"commitSha\":\"abcdef\"}", "{\"offset\":-1}")) {
            assertThat(invoke(LIST, args).success()).isFalse();
        }
        assertThat(invoke(READ, "{}").success()).isFalse();
        verifyNoInteractions(sources);
    }

    @Test void pathFailureCanBeCorrectedAndContinuationReturnsOnlyFileText() {
        UUID build = UUID.randomUUID();
        GitSourceResolver.Source source = new GitSourceResolver.Source("repo", "hidden", "0".repeat(40), build);
        GitRepositoryFiles.Snapshot snapshot = mock(GitRepositoryFiles.Snapshot.class);
        when(sources.resolve(scope.environmentId())).thenReturn(source);
        doReturn(snapshot).when(git).open(source);
        when(snapshot.read(README, 0)).thenThrow(new AgentTool.InputError("路径不存在"));
        when(snapshot.read(README, 80)).thenReturn(new GitRepositoryFiles.FilePage(README, "末尾", null));
        // 经过运行器实际使用的 prepare/get 路径，操作时的可更正错误也是工具回执。
        assertThat(invoke(READ, "{\"path\":\"README.md\"}").success()).isFalse();
        Message result = invoke(READ, "{\"path\":\"README.md\",\"offset\":80}");
        assertThat(result.success()).isTrue();
        assertThat(json.readTree(result.content()).propertyNames()).containsExactlyInAnyOrder(PATH, "content", "nextOffset");
        assertThat(result.content()).contains("末尾").doesNotContain(source.branchName(), source.activeCommitSha(), build.toString());
        assertThat(scope.version().buildId()).isEqualTo(build);
    }

    private Message invoke(String tool, String args) {
        return tools.prepare(new Message.ToolCall(CALL, tool, args), scope, List.of(), () -> {}).get();
    }
}
