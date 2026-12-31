package com.dataagent.tool.workflow;

import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.tool.AwaitUserInputResult;
import com.dataagent.model.tool.StartWorkflowResult;
import com.dataagent.model.workflow.StartWorkflowArguments;
import com.dataagent.tool.AbstractTool;
import com.dataagent.tool.ToolSchemaGenerator;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import lombok.Getter;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/** 请求启动一个已注册工作流的中断型工具，执行前必须经用户确认目标工作流与任务要求。 */
public final class StartWorkflowTool extends AbstractTool<StartWorkflowArguments, AwaitUserInputResult> {
    public static final String NAME = "startWorkFlow";
    public static final String QUESTION_KIND = "startWorkflow";
    public static final String ACTION_CONFIRM = "confirmWorkflow";
    public static final String ACTION_CANCEL = "cancelWorkflow";
    public static final String CONFIRM_REPLY = "确认启动工作流";

    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();
    private final Map<String, String> workflowDescriptionsByName;
    @Getter
    private final ToolDefinition toolDefinition;

    public StartWorkflowTool(Map<String, String> workflowDescriptionsByName) {
        Map<String, String> sorted = new TreeMap<>(workflowDescriptionsByName);
        this.workflowDescriptionsByName = Collections.unmodifiableMap(sorted);
        StringBuilder usage = new StringBuilder("请求启动指定的已注册工作流（调用后将先向用户展示目标工作流与任务要求并等待确认）。可选工作流：");
        sorted.forEach((name, description) -> usage.append("\n- ").append(name).append(" — ").append(description));
        this.toolDefinition = ToolDefinition.builder().name(NAME)
                .description(usage.toString())
                .inputSchema(ToolSchemaGenerator.generateForType(StartWorkflowArguments.class,
                        Map.of("workflow", Map.of("enum", sorted.keySet())))).build();
    }

    public static boolean isConfirmed(String answerText) {
        return answerText != null && CONFIRM_REPLY.equals(answerText.strip());
    }

    public StartWorkflowResult resolveConfirmed(String arguments) {
        return validate(parse(arguments));
    }

    @Override
    protected StartWorkflowArguments parse(String arguments) {
        JsonNode input;
        try {
            input = JSON_MAPPER.readTree(arguments);
        } catch (JacksonException failure) {
            throw new IllegalArgumentException("工作流参数格式无效", failure);
        }
        JsonNode workflow = input.path("workflow");
        JsonNode request = input.path("request");
        return new StartWorkflowArguments(workflow.isString() ? workflow.asString() : null,
                request.isString() ? request.asString() : null);
    }

    @Override
    public AwaitUserInputResult execute(StartWorkflowArguments input, ToolContext context) {
        StartWorkflowResult verified = validate(input);
        String description = workflowDescriptionsByName.get(verified.workflowName());
        String questionText = "即将启动工作流 **" + verified.workflowName() + "**（" + description + "），请确认是否允许进入：\n\n"
                + "**任务要求**：\n" + verified.confirmedRequest();
        PendingQuestion question = new PendingQuestion(toolCallId(context), questionText, List.of(),
                QUESTION_KIND, List.of(ACTION_CONFIRM, ACTION_CANCEL));
        return new AwaitUserInputResult(question);
    }

    private StartWorkflowResult validate(StartWorkflowArguments input) {
        if (input.workflow() == null || !workflowDescriptionsByName.containsKey(input.workflow())) {
            throw new IllegalArgumentException("请选择已注册的工作流");
        }
        if (input.request() == null || input.request().isBlank()) {
            throw new IllegalArgumentException("工作流请求不能为空");
        }
        return new StartWorkflowResult(input.workflow(), input.request());
    }
}
