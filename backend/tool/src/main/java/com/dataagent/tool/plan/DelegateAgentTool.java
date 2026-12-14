package com.dataagent.tool.plan;

import com.dataagent.model.plan.DelegateAgentArguments;
import com.dataagent.model.tool.StartWorkflowResult;
import com.dataagent.tool.AbstractTool;
import com.dataagent.tool.ToolSchemaGenerator;
import java.util.List;
import java.util.Map;
import lombok.Getter;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.util.Assert;
import tools.jackson.databind.json.JsonMapper;

public final class DelegateAgentTool extends AbstractTool<DelegateAgentArguments, StartWorkflowResult> {
    public static final String NAME = "delegate_agent";
    public static final String AGENT = "knowledge-analyst";
    public static final String WORKFLOW = "agent-knowledge-analyst";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Getter private final ToolDefinition toolDefinition = ToolDefinition.builder().name(NAME)
            .description("单独委派只读知识分析助手核对业务口径。task 包含明确任务及必要上下文，等待结论后再推进计划。")
            .inputSchema(ToolSchemaGenerator.generateForType(DelegateAgentArguments.class,
                    Map.of("agent", Map.of("enum", List.of(AGENT))))).build();

    @Override
    protected DelegateAgentArguments parse(String input) {
        return JSON.readValue(input, DelegateAgentArguments.class);
    }

    @Override
    public StartWorkflowResult execute(DelegateAgentArguments input, ToolContext context) {
        Assert.isTrue(AGENT.equals(input.agent()), "请选择可用的分析助手");
        Assert.hasText(input.task(), "请提供委派任务");
        return new StartWorkflowResult(WORKFLOW, input.task());
    }
}
