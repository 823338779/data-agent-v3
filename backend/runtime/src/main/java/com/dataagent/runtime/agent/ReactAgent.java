package com.dataagent.runtime.agent;

import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.agent.ModelCallResult;
import com.dataagent.model.agent.ReactRunResult;
import com.dataagent.model.agent.ReactRunScope;
import com.dataagent.model.agent.RunContext;
import com.dataagent.model.exception.ReactIterationLimitException;
import com.dataagent.model.tool.AgentTool;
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

/** 聊天和工作流节点共用的纯净 ReAct 循环。不依赖 WorkflowRunner，通过只读 ReactRunScope 区分作用域。 */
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
        return forNodeWithTools(name, systemPrompt, allowed);
    }

    public ReactAgent forNodeWithTools(String name, String nodeSystemPrompt, Set<String> allowed) {
        Assert.hasText(nodeSystemPrompt, "节点系统提示词不能为空");
        ReactAgent node = forNode(name);
        return new ReactAgent(name, nodeSystemPrompt, model, hooks, executor,
                () -> node.toolProvider.get().filter(tool -> allowed.contains(tool.getToolDefinition().name())));
    }

    public ReactRunResult run(RunExecution runExecution, AgentLoopState state, String answerText, ReactRunScope scope) {
        return executeWithHooks(runExecution, state, (tools, attributes) -> {
            ToolBatchExecutor batches = new ToolBatchExecutor(runExecution, state, tools, executor, scope);
            if (state.getPendingToolBatch() != null) {
                batches.resumeChatAnswer(answerText);
            }
            return reactLoop(runExecution, state, tools, attributes, scope, batches);
        });
    }

    /** 工作流完成后回填 startWorkFlow 回执并跳过同批尾部调用，交回主 Agent 生成最终总结。 */
    public ReactRunResult resumeAfterWorkflow(RunExecution runExecution, AgentLoopState state,
            String workflowResult, long durationMs, int callModelIteration) {
        ReactRunScope rootScope = ReactRunScope.root();
        return executeWithHooks(runExecution, state, (tools, attributes) -> {
            ToolBatchExecutor batches = new ToolBatchExecutor(runExecution, state, tools, executor, rootScope);
            batches.completeWorkflowCall(workflowResult, durationMs, callModelIteration);
            return reactLoop(runExecution, state, tools, attributes, rootScope, batches);
        });
    }

    private ReactRunResult executeWithHooks(RunExecution runExecution, AgentLoopState state,
            java.util.function.BiFunction<Map<String, AgentTool>, Map<String, Object>, ReactRunResult> body) {
        RunContext context = runExecution.runContext();
        Map<String, AgentTool> tools = resolveTools();
        Map<String, Object> attributes = new HashMap<>();
        try {
            hooks.before(hook -> hook.beforeAgent(context.identity(), context.sessionId(), tools, attributes));
            ReactRunResult outcome = body.apply(tools, attributes);
            hooks.after(hook -> hook.afterAgent(state));
            return outcome;
        } catch (RuntimeException failure) {
            hooks.onError(state, failure);
            throw failure;
        }
    }

    private ReactRunResult reactLoop(RunExecution runExecution, AgentLoopState state, Map<String, AgentTool> tools,
            Map<String, Object> attributes, ReactRunScope scope, ToolBatchExecutor batches) {
        RunProgress progress = runExecution.progress();
        while (state.getPendingToolBatch() == null && state.getStopCode() == null) {
            if (state.getLoopIteration() >= MAX_MODEL_ITERATIONS) {
                throw new ReactIterationLimitException();
            }
            state.setLoopIteration(state.getLoopIteration() + 1);
            // 若批次中止信号禁用了主 Agent 工具，则主 Agent 仅生成最终说明，不再调用工具。
            Map<String, AgentTool> available = scope.isRoot() && progress.rootToolsDisabled() ? Map.of() : tools;
            ToolCallingChatOptions options = model.options(runExecution, agentName, available);
            hooks.before(hook -> hook.beforeModel(runExecution, state, options, scope));
            progress.nextModelCall();
            if (scope.isRoot()) {
                runExecution.events().modelStarted();
            }
            ModelCallResult result = model.call(runExecution, state, available, attributes, options, scope);
            state.appendMessage(result.reply());
            hooks.after(hook -> hook.afterModel(state));

            AssistantMessage reply = state.lastAssistant();
            if (!reply.hasToolCalls()) {
                return ReactRunResult.finished();
            }
            ReactRunResult batchResult = batches.execute(reply, result.options());
            if (batchResult.isWorkflowHandoff()) {
                return batchResult;
            }
        }
        return ReactRunResult.finished();
    }
}
