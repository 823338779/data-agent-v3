package com.dataagent.runtime.workflow;

import com.dataagent.model.knowledge.KnowledgeContextKeys;
import com.dataagent.model.workflow.ReactNodeOutcome;
import com.dataagent.model.workflow.WorkflowRunContext;
import com.dataagent.model.workflow.WorkflowReactState;
import com.dataagent.model.workflow.WorkflowUserAnswer;
import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.runtime.agent.ReactLoop;
import com.dataagent.runtime.agent.RunExecution;
import com.dataagent.tool.workflow.StartWorkflowTool;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.util.Assert;

/** ReAct Agent 节点：声明节点使用的 Agent、输出业务键以及完成后处理动作。 */
public record ReactAgentNode(
        ReactAgent agent,
        String outputDataKey,
        Consumer<WorkflowNodeContext> afterComplete) implements WorkflowNode {
    /** 匹配 Agent 节点指令模板中的单层 {fieldName} 占位符，忽略双大括号转义。 */
    private static final Pattern STATE_FIELD = Pattern.compile("(?<!\\{)\\{([a-zA-Z_][a-zA-Z0-9_]*)\\}(?!\\})");

    public ReactAgentNode {
        Assert.hasText(agent.instructionTemplate(), "工作流 Agent 必须配置 instructionTemplate");
        Assert.hasText(outputDataKey, "工作流 Agent 节点必须配置 outputDataKey");
    }

    @Override
    public void execute(WorkflowNodeContext nodeContext, WorkflowRunContext runContext) {
        String input = null;
        String retrievalQuery = null;
        WorkflowReactState activeReactState = nodeContext.getActiveReactState();
        // 首次进入该节点时按业务数据渲染指令模板，并初始化空的节点 ReAct 帧。
        if (activeReactState == null) {
            Matcher matcher = STATE_FIELD.matcher(agent.instructionTemplate());
            StringBuilder rendered = new StringBuilder();
            while (matcher.find()) {
                String value = Objects.toString(nodeContext.businessData().get(matcher.group(1)), "");
                if (retrievalQuery == null && !value.isBlank()) {
                    retrievalQuery = value;
                }
                matcher.appendReplacement(rendered, Matcher.quoteReplacement(value));
            }
            matcher.appendTail(rendered);
            input = rendered.toString();
            activeReactState = new WorkflowReactState(nodeContext.nodeVisitId(), agent.agentName(), List.of(), 0, null);
            nodeContext.setActiveReactState(activeReactState);
        }
        // 返工重访同一节点不复用上次访问的模型消息或轮次。
        if (!activeReactState.nodeVisitId().equals(nodeContext.nodeVisitId()) || !activeReactState.agentName().equals(agent.agentName())) {
            throw new IllegalStateException("活动 ReAct 与当前访问不匹配");
        }
        // 若此前该节点内因 ask_user 暂停，则恢复前必须已有匹配的用户答复。
        WorkflowUserAnswer answer = nodeContext.consumeAnswerIfWaiting();
        // 剥离 startWorkFlow 防止嵌套启动工作流，并在当前 Run 内驱动 ReAct 子循环。
        List<ToolCallback> nodeTools = agent.tools().stream()
                .filter(tool -> !StartWorkflowTool.NAME.equals(tool.getToolDefinition().name()))
                .toList();
        Map<String, ToolCallback> nodeToolsByName = new LinkedHashMap<>();
        nodeTools.forEach(tool -> nodeToolsByName.put(tool.getToolDefinition().name(), tool));
        Map<String, Object> nodeToolContext = new LinkedHashMap<>(runContext.toolContext());
        if (retrievalQuery != null) {
            nodeToolContext.put(KnowledgeContextKeys.RETRIEVAL_QUERY, retrievalQuery);
        }
        RunExecution execution = RunExecution.forWorkflowNode(
                runContext.identity(), runContext.sessionId(), runContext.runId(),
                nodeToolContext, runContext.eventConsumer(),
                runContext.nextMessageSequence(), runContext.runModelIteration());
        ReactNodeOutcome result = new ReactLoop(agent, execution, nodeTools, nodeToolsByName)
                .run(activeReactState, answer, input);
        nodeContext.applyReactOutcome(result, outputDataKey);
        afterComplete.accept(nodeContext);
    }
}
