package com.dataagent.runtime.agent;

import com.dataagent.model.agent.AgentRunContext;
import com.dataagent.model.agent.AgentState;
import com.dataagent.model.agent.ModelCallResult;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.model.exception.ReactIterationLimitException;
import com.dataagent.runtime.hook.AgentHooks;
import com.dataagent.runtime.toolexecutor.ToolBatchExecutor;
import com.dataagent.runtime.toolexecutor.ToolExecutor;
import com.dataagent.tool.workflow.StartWorkflowTool;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import lombok.Getter;
import lombok.experimental.Accessors;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.util.Assert;

/** 聊天和工作流节点共用的 ReAct 循环。Agent 只持有可复用的依赖和工具范围。 */
@Accessors(fluent = true)
public final class ReactAgent {
    private static final int MAX_MODEL_ITERATIONS = 100;

    @Getter private final String agentName;
    @Getter private final String systemPrompt;
    private final ModelStreamCaller model;
    private final AgentHooks hooks;
    private final ToolExecutor executor;
    private final Map<String, ToolCallback> tools;

    public ReactAgent(String agentName, String systemPrompt, ModelStreamCaller model, AgentHooks hooks,
            ToolExecutor executor, List<ToolCallback> callbacks) {
        this.agentName = agentName;
        this.systemPrompt = systemPrompt;
        this.model = model;
        this.hooks = hooks;
        this.executor = executor;
        Map<String, ToolCallback> byName = new LinkedHashMap<>();
        for (ToolCallback tool : callbacks) {
            String name = tool.getToolDefinition().name();
            Assert.hasText(name, "工具名称不能为空");
            Assert.isTrue(!tool.getToolMetadata().returnDirect(), "当前版本不支持 returnDirect 工具：" + name);
            Assert.isTrue(byName.put(name, tool) == null, "工具名称重复：" + name);
        }
        this.tools = Collections.unmodifiableMap(byName);
    }

    /** 节点只能缩小聊天工具范围，不能递归启动工作流。 */
    public ReactAgent forNode(String name, String... excludedTools) {
        Set<String> excluded = Set.of(excludedTools);
        List<ToolCallback> available = tools.entrySet().stream()
                .filter(entry -> !StartWorkflowTool.NAME.equals(entry.getKey()) && !excluded.contains(entry.getKey()))
                .map(Map.Entry::getValue).toList();
        return new ReactAgent(name, systemPrompt, model, hooks, executor, available);
    }

    public void run(RunExecution run, AgentState state, String retrievalQuery, UserAnswer answer) {
        AgentRunContext context = new AgentRunContext(run.identity(), run.sessionId(), run.runId(), agentName,
                run.toolContext(), state, retrievalQuery, answer);
        try {
            hooks.before(hook -> hook.beforeAgent(context));
            react(run, context);
            hooks.after(hook -> hook.afterAgent(context));
        } catch (RuntimeException failure) {
            hooks.onError(context, failure);
            throw failure;
        }
    }

    private void react(RunExecution run, AgentRunContext context) {
        AgentState state = context.state();
        ToolCallingChatOptions options = model.options(context, List.copyOf(tools.values()));
        ToolBatchExecutor batches = new ToolBatchExecutor(run, context, tools, executor);
        if (state.getPendingToolBatch() != null) batches.resume(options);

        while (state.getPendingToolBatch() == null && state.getWorkflowHandoff() == null) {
            if (state.getModelIteration() >= MAX_MODEL_ITERATIONS) throw new ReactIterationLimitException();
            state.setModelIteration(state.getModelIteration() + 1);
            hooks.before(hook -> hook.beforeModel(context, options));
            run.startModel();
            ModelCallResult result = model.call(context, options, tools, run::textDelta);
            state.appendMessage(result.reply());
            hooks.after(hook -> hook.afterModel(context));

            AssistantMessage reply = state.lastAssistant();
            if (!reply.hasToolCalls()) return;
            batches.execute(reply, result.options());
        }
    }
}
