package com.dataagent.runtime.agent;

import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.agent.ModelCallResult;
import com.dataagent.model.agent.RunContext;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.model.exception.ReactIterationLimitException;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.runtime.hook.AgentHooks;
import com.dataagent.runtime.toolexecutor.ToolBatchExecutor;
import com.dataagent.runtime.toolexecutor.ToolExecutor;
import com.dataagent.runtime.workflow.WorkflowRunner;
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
    private Map<String, AgentTool> resolveTools() {
        Map<String, AgentTool> byName = new LinkedHashMap<>();
        toolProvider.get().forEach(tool -> {
            String name = tool.getToolDefinition().name();
            Assert.hasText(name, "工具名称不能为空");
            Assert.isTrue(!tool.getToolMetadata().returnDirect(), "当前版本不支持 returnDirect 工具：" + name);
            Assert.isTrue(byName.put(name, tool) == null, "工具名称重复：" + name);
        });
        return Collections.unmodifiableMap(byName);
    }

    /** 节点只能缩小聊天工具范围，强制排除嵌套启动工作流与长期记忆写工具。 */
    public ReactAgent forNode(String name, String... excludedTools) {
        Set<String> excluded = Set.of(excludedTools);
        return new ReactAgent(name, systemPrompt, model, hooks, executor, () -> toolProvider.get().filter(tool -> {
            String toolName = tool.getToolDefinition().name();
            return !StartWorkflowTool.NAME.equals(toolName)
                    && !MemoryTool.isWrite(toolName)
                    && !excluded.contains(toolName);
        }));
    }

    public ReactAgent forNodeWithTools(String name, Set<String> allowed) {
        ReactAgent node = forNode(name);
        return new ReactAgent(name, systemPrompt, model, hooks, executor,
                () -> node.toolProvider.get().filter(tool -> allowed.contains(tool.getToolDefinition().name())));
    }

    public void run(RunExecution runExecution, AgentLoopState state, UserAnswer answer, WorkflowRunner workflows) {
        RunContext context = runExecution.context();
        Map<String, AgentTool> tools = resolveTools();
        Map<String, Object> attributes = new HashMap<>();
        try {
            hooks.before(hook -> hook.beforeAgent(context.identity(), context.sessionId(), tools, answer, attributes));
            react(runExecution, state, tools, attributes, answer, workflows);
            hooks.after(hook -> hook.afterAgent(state));
        } catch (RuntimeException failure) {
            hooks.onError(state, failure);
            throw failure;
        }
    }

    private void react(RunExecution runExecution, AgentLoopState state, Map<String, AgentTool> tools,
            Map<String, Object> attributes, UserAnswer answer, WorkflowRunner workflows) {
        RunContext context = runExecution.context();
        RunState runState = runExecution.state();
        RunWorkflowTrack workflowTrack = runExecution.workflow();
        boolean root = !workflowTrack.inWorkflow();
        ToolBatchExecutor batches = new ToolBatchExecutor(runExecution, state, tools, executor, workflows);
        if (state.getPendingToolBatch() != null) {
            batches.resume(model.options(runExecution, agentName, tools), answer);
        }

        while (state.getPendingToolBatch() == null && state.getStopCode() == null) {
            if (state.getLoopIteration() >= MAX_MODEL_ITERATIONS) {
                throw new ReactIterationLimitException();
            }
            state.setLoopIteration(state.getLoopIteration() + 1);
            // 若批次中止信号禁用了主 Agent 工具，则主 Agent 仅生成最终说明，不再调用工具。
            Map<String, AgentTool> available = root && runState.rootToolsDisabled() ? Map.of() : tools;
            ToolCallingChatOptions options = model.options(runExecution, agentName, available);
            hooks.before(hook -> hook.beforeModel(context.identity(), state, options));
            int iteration = runState.nextModelIteration();
            if (root) {
                runExecution.events().modelStarted(iteration);
            }
            ModelCallResult result = model.call(runExecution, state, available, attributes, options);
            state.appendMessage(result.reply());
            hooks.after(hook -> hook.afterModel(state));

            AssistantMessage reply = state.lastAssistant();
            if (!reply.hasToolCalls()) {
                return;
            }
            batches.execute(reply, result.options());
        }
    }
}
