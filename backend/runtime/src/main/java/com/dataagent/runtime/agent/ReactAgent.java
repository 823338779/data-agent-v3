package com.dataagent.runtime.agent;

import com.dataagent.model.agent.AgentState;
import com.dataagent.model.agent.ModelCallResult;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.model.exception.ReactIterationLimitException;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.model.workflow.WorkflowHandoff;
import com.dataagent.runtime.hook.AgentHooks;
import com.dataagent.runtime.toolexecutor.ToolBatchExecutor;
import com.dataagent.runtime.toolexecutor.ToolExecutor;
import com.dataagent.tool.memory.MemoryTool;
import com.dataagent.tool.workflow.StartWorkflowTool;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.stream.Stream;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.experimental.Accessors;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.util.Assert;

/** 聊天和工作流节点共用的 ReAct 循环。Agent 只持有可复用的依赖和工具范围。 */
@RequiredArgsConstructor
@Accessors(fluent = true)
public final class ReactAgent {
    private static final int MAX_MODEL_ITERATIONS = 100;

    @Getter private final String agentName;
    @Getter private final String systemPrompt;
    private final ModelStreamCaller model;
    private final AgentHooks hooks;
    private final ToolExecutor executor;
    private final Supplier<Stream<AgentTool>> toolProvider;

    /** 每次访问从 Spring 获取工具，让多例工具的描述只属于本次执行。 */
    private Map<String, AgentTool> resolveTools(boolean inWorkflow) {
        Map<String, AgentTool> byName = new LinkedHashMap<>();
        toolProvider.get().forEach(tool -> {
            String name = tool.getToolDefinition().name();
            if (inWorkflow && MemoryTool.isWrite(name)) return;
            Assert.hasText(name, "工具名称不能为空");
            Assert.isTrue(!tool.getToolMetadata().returnDirect(), "当前版本不支持 returnDirect 工具：" + name);
            Assert.isTrue(byName.put(name, tool) == null, "工具名称重复：" + name);
        });
        return Collections.unmodifiableMap(byName);
    }

    /** 节点只能缩小聊天工具范围，不能递归启动工作流。 */
    public ReactAgent forNode(String name, String... excludedTools) {
        Set<String> excluded = Set.of(excludedTools);
        return new ReactAgent(name, systemPrompt, model, hooks, executor, () -> toolProvider.get().filter(tool -> {
            String toolName = tool.getToolDefinition().name();
            return !StartWorkflowTool.NAME.equals(toolName) && !excluded.contains(toolName);
        }));
    }

    public WorkflowHandoff run(RunExecution run, AgentState state, UserAnswer answer) {
        RunState runState = run.state();
        Map<String, AgentTool> tools = resolveTools(runState.inWorkflow());
        Map<String, Object> attributes = new HashMap<>();
        try {
            hooks.before(hook -> hook.beforeAgent(runState.identity(), runState.sessionId(), tools, answer, attributes));
            WorkflowHandoff handoff = react(run, state, tools, attributes, answer);
            hooks.after(hook -> hook.afterAgent(state, handoff));
            return handoff;
        } catch (RuntimeException failure) {
            hooks.onError(state, failure);
            throw failure;
        }
    }

    private WorkflowHandoff react(RunExecution run, AgentState state, Map<String, AgentTool> tools,
            Map<String, Object> attributes, UserAnswer answer) {
        RunState runState = run.state();
        ToolCallingChatOptions options = model.options(run, agentName, tools);
        ToolBatchExecutor batches = new ToolBatchExecutor(run, state, tools, executor);
        WorkflowHandoff handoff = state.getPendingToolBatch() == null ? null : batches.resume(options, answer);

        while (state.getPendingToolBatch() == null && handoff == null) {
            if (state.getAgentIteration() >= MAX_MODEL_ITERATIONS) {
                throw new ReactIterationLimitException();
            }
            state.setAgentIteration(state.getAgentIteration() + 1);
            hooks.before(hook -> hook.beforeModel(runState.identity(), state, options));
            int iteration = runState.nextModelIteration();
            if (!runState.inWorkflow()) run.events().modelStarted(iteration);
            ModelCallResult result = model.call(run, state, tools, attributes, options);
            state.appendMessage(result.reply());
            hooks.after(hook -> hook.afterModel(state));

            AssistantMessage reply = state.lastAssistant();
            if (!reply.hasToolCalls()) {
                return null;
            }
            handoff = batches.execute(reply, result.options());
        }
        return handoff;
    }
}
