package com.dataagent.tool.skills;

import java.io.IOException;
import java.io.UncheckedIOException;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.JsonHelper;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import org.springframework.stereotype.Component;

/** 将选中的技能正文作为普通工具回执交给模型，沿用现有事件与持久化链路。 */
@Component
@AllArgsConstructor
public final class ReadSkillTool implements ToolCallback {
    private static final JsonHelper JSON_HELPER = new JsonHelper();
    private static final ToolDefinition DEFINITION = ToolDefinition.builder().name("read_skill")
            .description("按技能目录中的名称读取 SKILL.md 完整正文；传入可选的 reference 时读取该技能 references 目录下的指定参考文档。任务符合技能描述时先调用本工具，再按正文执行。")
            .inputSchema(JsonSchemaGenerator.generateForType(ReadSkillArguments.class)).build();

    private final FileSystemSkillRegistry skillRegistry;

    private record ReadSkillArguments(
            @JsonProperty("skill_name")
            @ToolParam(description = "技能目录中的准确名称，不是文件路径或工具名称") String skillName,
            @JsonProperty("reference")
            @ToolParam(required = false, description = "可选，技能正文指引的 references 目录下的参考文档名，例如 intent-to-mql.md") String reference) { }

    @Override
    public ToolDefinition getToolDefinition() {
        return DEFINITION;
    }

    @Override
    public String call(String toolInput) {
        ReadSkillArguments input = JSON_HELPER.fromJson(toolInput, ReadSkillArguments.class);
        try {
            return skillRegistry.readSkill(input.skillName(), input.reference());
        } catch (IOException failure) {
            throw new UncheckedIOException("读取技能失败：" + input.skillName(), failure);
        }
    }

    @Override
    public String call(String toolInput, ToolContext context) {
        return call(toolInput);
    }
}
