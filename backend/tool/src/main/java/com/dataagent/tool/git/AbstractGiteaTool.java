package com.dataagent.tool.git;

import com.dataagent.model.git.GitRepositoryException;
import com.dataagent.model.git.GitToolError;
import com.dataagent.tool.AbstractTool;
import lombok.Getter;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.execution.ToolExecutionException;

/** Gitea 工具共享上下文和错误回执。 */
public abstract class AbstractGiteaTool<I, O> extends AbstractTool<I, O> {
    @Getter
    private final ToolDefinition toolDefinition;

    AbstractGiteaTool(ToolDefinition toolDefinition) {
        this.toolDefinition = toolDefinition;
    }

    @Override
    public String call(String input) {
        throw error(missingToolContext(), null);
    }

    private static GitRepositoryException missingToolContext() {
        return new GitRepositoryException("MISSING_TOOL_CONTEXT", "请从聊天轮次调用该工具。");
    }

    @Override
    protected O executeInput(String input, ToolContext context) {
        try {
            return super.executeInput(input, context);
        } catch (GitRepositoryException failure) {
            throw error(failure, null);
        }
    }

    ToolExecutionException error(GitRepositoryException failure, GitRepositorySnapshot snapshot) {
        GitToolError result = new GitToolError(failure.code(), failure.getMessage(), failure.missingFields(),
                snapshot == null ? null : snapshot.target.repositoryName(),
                snapshot == null ? null : snapshot.target.branchName(),
                snapshot == null ? null : snapshot.baseCommitSha);
        return new ToolExecutionException(toolDefinition, new IllegalArgumentException(JSON_HELPER.toJson(result), failure));
    }
}
