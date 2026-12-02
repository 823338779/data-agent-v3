package com.datagent.tool.git;

import com.datagent.persistence.SessionMessage;
import com.datagent.tool.ToolInputException;
import com.datagent.tool.ToolInvocation;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.ai.tool.ToolCallback;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class RepositoryFileToolsTest {
    private static final String PATH = "path", OFFSET = "offset", README = "README.md";
    private static final String LIST = "list_directory", READ = "read_file", CALL = "call";
    private final GitSourceResolver sources = mock(GitSourceResolver.class);
    private final GitRepositoryFiles git = spy(new GitRepositoryFiles("", Path.of("."), sources));
    private final JsonMapper json = JsonMapper.builder().build();
    /** 环境问答的目录、文件回调只接受相对路径和分页参数。 */
    private final ToolCallback list = new ListDirectoryTool(git).callback(false);
    private final ToolCallback read = new ReadFileTool(git).callback(false);
    private final AtomicInteger starts = new AtomicInteger();
    private final GitRepositoryFiles.Scope scope = new GitRepositoryFiles.Scope(UUID.randomUUID(), new GitRepositoryFiles.BuildVersion());

    @Test void acceptsOnlyRelativeNavigationArguments() {
        assertThat(schema(list).path("properties").propertyNames()).containsExactlyInAnyOrder(PATH, OFFSET);
        assertThat(schema(read).path("properties").propertyNames()).containsExactlyInAnyOrder(PATH, OFFSET);
        for (String args : List.of("{\"repository\":\"override\"}", "{\"branchName\":\"main\"}",
                "{\"environmentId\":\"another\"}", "{\"commitSha\":\"abcdef\"}", "{\"offset\":-1}", "{\"offset\":2147483648}", "{\"path\":\"../private\"}")) {
            assertThat(invoke(list, args).success()).isFalse();
        }
        assertThat(invoke(read, "{}").success()).isFalse();
        assertThat(starts.get()).isZero();
        verifyNoInteractions(sources);
    }

    @Test void modelingReadsAloneExposeTheOptionalSnapshotArgument() {
        // 两个建模工具可以固定提交，目录首次可省略路径，读取文件必须给出路径。
        var callbacks = List.of(new ListDirectoryTool(git).callback(true), new ReadFileTool(git).callback(true));
        assertThat(callbacks).extracting(tool -> tool.getToolDefinition().name()).containsExactlyInAnyOrder(LIST, READ);
        for (ToolCallback callback : callbacks) {
            JsonNode definition = schema(callback);
            assertThat(definition.path("properties").propertyNames()).containsExactlyInAnyOrder(PATH, OFFSET, "commitSha");
            assertThat(definition.path("additionalProperties").asBoolean()).isFalse();
            if (READ.equals(callback.getToolDefinition().name())) {
                assertThat(definition.path("required")).isEqualTo(json.valueToTree(List.of(PATH)));
            } else {
                assertThat(definition.path("required").isEmpty()).isTrue();
            }
        }
    }

    private JsonNode schema(ToolCallback callback) {
        return json.readTree(callback.getToolDefinition().inputSchema());
    }

    @Test void pathFailureCanBeCorrectedAndContinuationReturnsOnlyFileText() {
        UUID build = UUID.randomUUID();
        GitSourceResolver.Source source = new GitSourceResolver.Source("repo", "hidden", "0".repeat(40), build);
        GitRepositoryFiles.Snapshot snapshot = mock(GitRepositoryFiles.Snapshot.class);
        when(sources.resolve(scope.environmentId())).thenReturn(source);
        doReturn(snapshot).when(git).open(source);
        when(snapshot.read(README, 0)).thenThrow(new ToolInputException("路径不存在"));
        when(snapshot.read(README, 80)).thenReturn(new GitRepositoryFiles.FilePage(README, "末尾", null));
        // 经过运行器实际使用的原生回调，操作时的可更正错误也是工具回执。
        assertThat(invoke(read, "{\"path\":\"README.md\"}").success()).isFalse();
        SessionMessage result = invoke(read, "{\"path\":\"README.md\",\"offset\":80}");
        assertThat(result.success()).isTrue();
        assertThat(json.readTree(result.content()).propertyNames()).containsExactlyInAnyOrder(PATH, "content", "nextOffset");
        assertThat(result.content()).contains("末尾").doesNotContain(source.branchName(), source.activeCommitSha(), build.toString());
        assertThat(scope.version().buildId()).isEqualTo(build);
    }

    private SessionMessage invoke(ToolCallback callback, String args) {
        SessionMessage.ToolCall request = new SessionMessage.ToolCall(CALL, callback.getToolDefinition().name(), args);
        ToolInvocation invocation = new ToolInvocation(request, scope, List.of(), json, starts::incrementAndGet);
        return invocation.execute(callback.getToolDefinition(), ctx -> callback.call(args, ctx.context()));
    }
}
