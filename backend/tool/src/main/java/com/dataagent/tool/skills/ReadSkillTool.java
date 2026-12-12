package com.dataagent.tool.skills;

import com.dataagent.model.skills.ReadSkillArguments;
import com.dataagent.model.skills.ReadSkillResponse;
import com.dataagent.tool.AbstractTool;
import java.io.IOException;
import java.io.UncheckedIOException;

import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import org.springframework.stereotype.Component;

/** 将选中的技能正文作为普通工具回执交给模型，沿用现有事件与持久化链路。 */
@Component
public final class ReadSkillTool extends AbstractTool<ReadSkillArguments, ReadSkillResponse> {
    private static final ToolDefinition DEFINITION = ToolDefinition.builder().name("read_skill")
            .description("按技能目录中的名称读取 SKILL.md 完整正文；传入可选的 reference 时读取该技能 references 目录下的指定参考文档。任务符合技能描述时先调用本工具，再按正文执行。")
            .inputSchema(JsonSchemaGenerator.generateForType(ReadSkillArguments.class)).build();

    private final FileSystemSkillRegistry skillRegistry;

    public ReadSkillTool(FileSystemSkillRegistry skillRegistry) {
        this.skillRegistry = skillRegistry;
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return DEFINITION;
    }

    @Override
    protected ReadSkillArguments parse(String input) {
        return JSON_HELPER.fromJson(input, ReadSkillArguments.class);
    }

    @Override
    public ReadSkillResponse execute(ReadSkillArguments input, ToolContext context) {
        try {
            return new ReadSkillResponse(skillRegistry.readSkill(input.skillName(), input.reference()));
        } catch (IOException failure) {
            throw new UncheckedIOException("读取技能失败：" + input.skillName(), failure);
        }
    }

    @Override
    protected String serialize(ReadSkillResponse response) {
        return response.content();
    }
}
