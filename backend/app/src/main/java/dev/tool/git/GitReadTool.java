package dev.tool.git;

import dev.tool.ToolTurn;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.json.JsonParser;
import org.springframework.stereotype.Component;

import java.util.Objects;

/** 按相对路径读取指定分支的文本，返回原始行号和原文。 */
@Component
public final class GitReadTool extends GiteaTool {
    static final String NAME = "git_read";
    private record Input(String repository, String branch, String path, @ToolParam(required = false) Integer startLine,
                         @ToolParam(required = false) Integer endLine) { }

    private static final ToolDefinition DEFINITION = definition(NAME,
            "按相对路径读取指定分支的文本，返回原始行号和原文。startLine 默认 1，endLine 可省略，两端均包含，续读用 nextLine。", Input.class);

    public GitReadTool() {
        super(DEFINITION);
    }

    @Override
    public String call(String toolInput, ToolContext context) {
        GitRepository.Snapshot snapshot = null;
        try {
            Input input = parse(toolInput, Input.class);
            snapshot = ToolTurn.from(context).repository().snapshot(input.repository(), input.branch());
            return JsonParser.toJson(snapshot.read(input.path(), Objects.requireNonNullElse(input.startLine(), 1), input.endLine()));
        } catch (GitRepository.Failure failure) {
            return error(failure, snapshot);
        }
    }
}
