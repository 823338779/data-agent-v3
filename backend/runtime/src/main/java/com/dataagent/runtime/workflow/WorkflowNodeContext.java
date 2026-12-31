package com.dataagent.runtime.workflow;

import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.model.tool.ToolBatchOrigin;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.agent.RunExecution;
import com.dataagent.runtime.helper.ConversationTranscript;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.execution.ToolExecutionException;

/** 一次工作流节点访问的执行上下文，隔离共享变量、工具上下文和节点停止状态。 */
public final class WorkflowNodeContext {
    private static final Pattern FIELD = Pattern.compile("(?<!\\{)\\{([a-zA-Z_][a-zA-Z0-9_]*)\\}(?!\\})");

    private final WorkflowSnapshot snapshot;
    private final Map<String, Object> variables;
    private final Map<String, Object> toolContext;
    private final RunExecution run;
    private String stopCode;

    WorkflowNodeContext(WorkflowSnapshot snapshot, Map<String, Object> toolContext, RunExecution run) {
        this.snapshot = snapshot;
        this.variables = ConversationTranscript.copyValues(snapshot.variables());
        this.toolContext = toolContext;
        this.run = run;
    }

    public Map<String, Object> variables() {
        return variables;
    }

    public PendingQuestion pendingQuestion() {
        return snapshot.pendingQuestion();
    }

    public Map<String, Object> toolContext() {
        return toolContext;
    }

    /** 人工和动作节点直接调用工具时也写公开请求和回执，不向 Agent 对话插入额外模型消息。 */
    public String callTool(AgentTool tool, String arguments) {
        ToolCall call = new ToolCall(UUID.randomUUID().toString(), "function", tool.getToolDefinition().name(), arguments);
        ToolBatchOrigin origin = new ToolBatchOrigin(run.runContext().runId(), run.progress().nextMessageSequence());
        run.persistence().recordAssistantToolRequest(AssistantMessage.builder().toolCalls(List.of(call)).build());
        run.progress().advanceMessageSequence();
        run.events().toolStarted(run.progress().modelCallCount(), call);
        long started = System.nanoTime();
        String result;
        try {
            result = tool.call(arguments, new ToolContext(toolContext));
        } catch (RuntimeException failure) {
            String message = failure instanceof ToolExecutionException error ? error.getCause().getMessage() : "工具执行失败";
            recordResult(origin, call, new ToolResultPart(call.id(), call.name(), List.of(TextPart.of(message)),
                    true, null, Map.of()), started);
            throw failure;
        }
        recordResult(origin, call, ConversationTranscript.toolResult(call, result), started);
        return result;
    }

    private void recordResult(ToolBatchOrigin origin, ToolCall call, ToolResultPart receipt, long started) {
        long duration = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        run.persistence().recordToolReceipt(origin, receipt, duration);
        run.progress().advanceMessageSequence();
        run.events().toolCommitted(run.progress().modelCallCount(), call, receipt, duration);
    }

    public String stopCode() {
        return stopCode;
    }

    public boolean isStopped() {
        return stopCode != null;
    }

    void markStopped(String code) {
        this.stopCode = code;
    }

    String renderInstruction(String template) {
        Matcher matcher = FIELD.matcher(template);
        StringBuilder rendered = new StringBuilder();
        while (matcher.find()) {
            String fieldValue = Objects.toString(variables.get(matcher.group(1)), "");
            matcher.appendReplacement(rendered, Matcher.quoteReplacement(fieldValue));
        }
        matcher.appendTail(rendered);
        return rendered.toString();
    }
}
