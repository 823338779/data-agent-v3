package dev.tool.git;

import dev.tool.ToolTurn;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.json.JsonParser;
import org.springframework.stereotype.Component;

import java.util.Objects;

/** 在指定分支逐字搜索 query。 */
@Component
public final class GitSearchTool extends GiteaTool {
    static final String NAME = "git_search";
    private record Input(String repository, String branch, String query, @ToolParam(required = false) String target,
                         @ToolParam(required = false) String path, @ToolParam(required = false) Integer offset) { }

    private static final ToolDefinition DEFINITION = definition(NAME,
            "在指定分支逐字搜索 query。target 默认为 content，按文件名搜索用 path。可用 path 限定目录，续页传 nextOffset。若返回 suggestedPath，可用 git_read 核对文件。", Input.class);

    public GitSearchTool() {
        super(DEFINITION);
    }

    @Override
    public String call(String toolInput, ToolContext context) {
        GitRepository.Snapshot snapshot = null;
        try {
            Input input = parse(toolInput, Input.class);
            snapshot = ToolTurn.from(context).repository().snapshot(input.repository(), input.branch());
            return JsonParser.toJson(snapshot.search(input.query(), input.target(), input.path(),
                    Objects.requireNonNullElse(input.offset(), 0)));
        } catch (GitRepository.Failure failure) {
            return error(failure, snapshot);
        }
    }
}
