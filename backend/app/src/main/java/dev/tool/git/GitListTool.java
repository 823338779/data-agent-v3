package dev.tool.git;

import dev.tool.ToolTurn;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.json.JsonParser;
import org.springframework.stereotype.Component;

import java.util.Objects;

/** 列出指定分支上目录的直接子项。 */
@Component
public final class GitListTool extends GiteaTool {
    static final String NAME = "git_list";
    private record Input(String repository, String branch, @ToolParam(required = false) String path,
                         @ToolParam(required = false) Integer offset) { }

    private static final ToolDefinition DEFINITION = definition(NAME,
            "列出指定分支上目录的直接子项。path 省略时从根目录开始，续页传 nextOffset。", Input.class);

    public GitListTool() {
        super(DEFINITION);
    }

    @Override
    public String call(String toolInput, ToolContext context) {
        GitRepository.Snapshot snapshot = null;
        try {
            Input input = parse(toolInput, Input.class);
            snapshot = ToolTurn.from(context).repository().snapshot(input.repository(), input.branch());
            return JsonParser.toJson(snapshot.list(input.path(), Objects.requireNonNullElse(input.offset(), 0)));
        } catch (GitRepository.Failure failure) {
            return error(failure, snapshot);
        }
    }
}
