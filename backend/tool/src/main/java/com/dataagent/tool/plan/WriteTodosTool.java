package com.dataagent.tool.plan;

import com.dataagent.model.plan.WriteTodosArguments;
import com.dataagent.model.tool.UpdatePlanResult;
import com.dataagent.tool.AbstractTool;
import com.dataagent.tool.ToolSchemaGenerator;
import lombok.Getter;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.util.Assert;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.json.JsonMapper;

public final class WriteTodosTool extends AbstractTool<WriteTodosArguments, UpdatePlanResult> {
    public static final String NAME = "write_todos";
    private static final JsonMapper JSON = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES).build();

    @Getter private final ToolDefinition toolDefinition = ToolDefinition.builder().name(NAME)
            .description("独占一轮更新完整清单。首次传 goal，后续只传 planId 和 todos。保留步骤 ID，完成写出产出，跳过、受阻或退回写原因。")
            .inputSchema(ToolSchemaGenerator.generateForType(WriteTodosArguments.class)).build();

    @Override
    protected WriteTodosArguments parse(String input) {
        try {
            return JSON.readValue(input, WriteTodosArguments.class);
        } catch (JacksonException invalid) {
            throw new IllegalArgumentException("请提供有效的完整计划和步骤状态", invalid);
        }
    }

    @Override
    public UpdatePlanResult execute(WriteTodosArguments input, ToolContext context) {
        Assert.isTrue((input.goal() == null) != (input.planId() == null), "首次传 goal，更新传 planId");
        Assert.hasText(input.goal() == null ? input.planId() : input.goal(), "目标或计划 ID 不能为空");
        Assert.notEmpty(input.todos(), "请提供完整步骤");
        return new UpdatePlanResult(input);
    }
}
