package dev.tool.git;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.json.JsonParser;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import org.springframework.stereotype.Component;
import java.util.List;

/** 在专用分支整批修改 models/ 下的 YAML。 */
@Component
public final class EditModelFilesTool implements ToolCallback {
    private static final String NAME = "edit_model_files";
    private static final String DESCRIPTION = "在专用分支整批修改 models/ 下的 YAML。expectedSha 传读取时的 commitSha；create 传 path、content，replace 传 path、唯一的 oldText 和 newText。";

    private record Input(String expectedSha, List<ModelFileEdits.Change> changes) { }

    private static final ToolDefinition DEFINITION = ToolDefinition.builder()
            .name(NAME).description(DESCRIPTION).inputSchema(JsonSchemaGenerator.generateForType(Input.class)).build();

    private final GitRepositoryFiles gitRepositoryFiles;

    EditModelFilesTool(GitRepositoryFiles gitRepositoryFiles) {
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
            return JsonParser.toJson(gitRepositoryFiles.edit(input.expectedSha(), input.changes()));
        } catch (IllegalArgumentException | IllegalStateException failure) {
            return JsonParser.toJson(failure.getMessage());
        }
    }

    @Override
    public String call(String toolInput, ToolContext toolContext) {
        return call(toolInput);
    }
}
