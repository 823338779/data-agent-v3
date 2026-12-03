package dev.tool.git;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.json.JsonParser;
import org.springframework.stereotype.Component;

import java.util.Objects;

/** 分页列出仓库的分支，只需仓库地址。 */
@Component
public final class GitBranchesTool extends GiteaTool {
    static final String NAME = "git_branches";
    private record Input(String repository, @ToolParam(required = false) Integer page) { }

    private static final ToolDefinition DEFINITION = definition(NAME,
            "列出当前 Gitea 仓库的分支名称。只需 repository，page 默认 1；有 nextPage 时据此续页。", Input.class);
    private final GiteaClient gitea;

    public GitBranchesTool(GiteaClient gitea) {
        super(DEFINITION);
        this.gitea = gitea;
    }

    @Override
    public String call(String toolInput, ToolContext context) {
        return call(toolInput);
    }

    @Override
    public String call(String toolInput) {
        try {
            Input input = parse(toolInput, Input.class);
            String name = gitea.repositoryName(input.repository());
            return JsonParser.toJson(gitea.branches(name, Objects.requireNonNullElse(input.page(), 1)));
        } catch (GitRepository.Failure failure) {
            return error(failure, null);
        }
    }
}
