package dev.tool.git;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.json.JsonParser;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import org.springframework.stereotype.Component;
import org.springframework.ai.tool.annotation.ToolParam;
import java.math.BigInteger;
import com.fasterxml.jackson.databind.node.ObjectNode;

/** 列出专用分支的直接子项。 */
@Component
public final class ListDirectoryTool implements ToolCallback {
    private static final String NAME = "list_directory";
    private static final String DESCRIPTION = "列出专用分支的直接子项。根目录传 {}，续页传回 nextOffset 和 commitSha。";

    private record Input(@ToolParam(required = false) String path, @ToolParam(required = false) BigInteger offset,
                         @ToolParam(required = false) String commitSha) { }

    private static final ToolDefinition DEFINITION = ToolDefinition.builder()
            .name(NAME).description(DESCRIPTION).inputSchema(JsonSchemaGenerator.generateForType(Input.class)).build();

    private final GitRepositoryFiles gitRepositoryFiles;

    ListDirectoryTool(GitRepositoryFiles gitRepositoryFiles) {
        this.gitRepositoryFiles = gitRepositoryFiles;
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return DEFINITION;
    }

    @Override
    public String call(String toolInput) {
        Input input = JsonParser.fromJson(toolInput, Input.class);
        try {
            String path = input.path() == null ? "" : input.path();
            int offset = GitRepositoryFiles.validate(path, input.offset(), false);
            var snapshot = gitRepositoryFiles.snapshot(input.commitSha(), offset);
            var page = snapshot.list(path, offset);
            ObjectNode result = JsonParser.getObjectMapper().valueToTree(page);
            result.put("commitSha", snapshot.sha);
            return result.toString();
        } catch (IllegalArgumentException | IllegalStateException failure) {
            return JsonParser.toJson(failure.getMessage());
        }
    }

    @Override
    public String call(String toolInput, ToolContext toolContext) {
        return call(toolInput);
    }
}
