package com.dataagent.runtime.agent;

import com.dataagent.model.plan.ExecutionPlan;
import com.dataagent.model.plan.PlanStatus;
import com.dataagent.runtime.plan.PlanState;
import com.dataagent.tool.plan.DelegateAgentTool;
import com.dataagent.tool.plan.WriteTodosTool;

import com.dataagent.model.agent.AgentState;
import com.dataagent.model.agent.ModelCallResult;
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
    private Map<String, AgentTool> resolveTools(boolean inWorkflow) {
        Map<String, AgentTool> byName = new LinkedHashMap<>();
        toolProvider.get().forEach(tool -> {
            String name = tool.getToolDefinition().name();
            // 工作流节点执行期间禁止注入长期记忆写工具，只允许查询记忆。
            if (inWorkflow && MemoryTool.isWrite(name)) {
                return;
            }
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
            // 工作流子节点强制排除 startWorkFlow，防止工作流内嵌套启动新工作流。
            return !StartWorkflowTool.NAME.equals(toolName) && !WriteTodosTool.NAME.equals(toolName)
                    && !DelegateAgentTool.NAME.equals(toolName) && !excluded.contains(toolName);
        }));
    }

    public ReactAgent forNodeWithTools(String name, Set<String> allowed) {
        ReactAgent node = forNode(name);
        return new ReactAgent(name, systemPrompt, model, hooks, executor,
                () -> node.toolProvider.get().filter(tool -> allowed.contains(tool.getToolDefinition().name())));
    }

    public void run(RunExecution runExecution, AgentState state, UserAnswer answer, WorkflowRunner workflows) {
        RunState runState = runExecution.state();
        // 根据当前是否正在工作流驱动期内解析可用工具：主 Agent 恢复时 inWorkflow() 为 false，拥有完整工具集。
        Map<String, AgentTool> tools = resolveTools(runState.inWorkflow());
        // 本次 Agent 访问共享的扩展属性容器，供 Hook 和拦截器传递上下文。
        Map<String, Object> attributes = new HashMap<>();
        try {
            // 触发所有 Hook 的进入回调（如刷新知识库目录、注入长期记忆上下文）。
            hooks.before(hook -> hook.beforeAgent(runState.identity(), runState.sessionId(), tools, answer, attributes));
            // 执行核心 ReAct 循环（包含挂起批次恢复与后续模型迭代）。
            react(runExecution, state, tools, attributes, answer, workflows);
            // 正常退出（含暂停等待或生成最终回复）时按逆序触发 Hook 退出回调。
            hooks.after(hook -> hook.afterAgent(state));
        } catch (RuntimeException failure) {
            // 发生异常时通知 Hook 做清理或记录，并继续向上抛出由 ChatRuntime 统一收尾。
            hooks.onError(state, failure);
            throw failure;
        }
    }

    private Map<String, AgentTool> turnTools(Map<String, AgentTool> tools, AgentState state, boolean odsStopped) {
        ExecutionPlan plan = PlanState.current(state);
        if (odsStopped) {
            // 已停止建模，仅允许主 Agent 收尾已有计划或直接总结。
            if (plan != null && plan.status() == PlanStatus.RUNNING && tools.containsKey(WriteTodosTool.NAME)) {
                return Map.of(WriteTodosTool.NAME, tools.get(WriteTodosTool.NAME));
            }
            return Map.of();
        }
        if (plan != null) return plan.status() == PlanStatus.RUNNING ? tools : Map.of();
        if (!tools.containsKey(DelegateAgentTool.NAME)) return tools;
        Map<String, AgentTool> available = new LinkedHashMap<>(tools);
        available.remove(DelegateAgentTool.NAME);
        return Collections.unmodifiableMap(available);
    }

    private void react(RunExecution runExecution, AgentState state, Map<String, AgentTool> tools,
            Map<String, Object> attributes, UserAnswer answer, WorkflowRunner workflows) {
        RunState runState = runExecution.state();
        boolean root = state == runState.chatState();
        String correction = null;
        // 构造工具批次执行器；主 Agent 传入 workflows 以驱动 startWorkFlow，工作流子节点传入 null。
        ToolBatchExecutor batches = new ToolBatchExecutor(runExecution, state, tools, executor, workflows);
        if (state.getPendingToolBatch() != null) {
            // 存在上一轮挂起的工具批次（ask_user 或 startWorkFlow）：先用本次用户答复恢复执行该批次。
            batches.resume(model.options(runExecution, agentName, tools), answer);
        }

        // 若恢复后批次仍处于暂停态（如工作流再次要求审阅），直接退出循环；否则继续 ReAct 迭代直到模型给出纯文本答复。
        while (state.getPendingToolBatch() == null
                && !(runState.inWorkflow() && state.getBusinessData().containsKey("odsStopCode"))) {
            // 防止死循环：单次访问达到最大迭代轮次上限时抛出异常终止。
            if (state.getAgentIteration() >= MAX_MODEL_ITERATIONS) {
                throw new ReactIterationLimitException();
            }
            // 推进当前 Agent 的本地迭代计数。
            state.setAgentIteration(state.getAgentIteration() + 1);
            Map<String, AgentTool> available = root ? turnTools(tools, state, runState.odsStopped()) : tools;
            ToolCallingChatOptions options = model.options(runExecution, agentName, available);
            // 调用模型前触发 Hook（例如历史消息超阈值时触发 ConversationSummarizerHook 压缩）。
            hooks.before(hook -> hook.beforeModel(runState.identity(), state, options));
            // 推进本次 Run 的全局模型轮次游标。
            int iteration = runState.nextModelIteration();
            // 仅主 Agent（非工作流节点执行期）向前端推送 MODEL_STARTED 事件。
            if (!runState.inWorkflow()) {
                runExecution.events().modelStarted(iteration);
            }
            // 流式调用底层大模型；工作流结果已作为 ToolResponseMessage 进入 state，主 Agent 在此看到并汇总。
            ModelCallResult result = model.call(runExecution, state, available, attributes, options, correction);
            correction = null;
            AssistantMessage response = result.reply();
            ExecutionPlan plan = root ? PlanState.current(state) : null;
            if (plan != null && plan.status() == PlanStatus.RUNNING) {
                if (!response.hasToolCalls()) {
                    runState.clearPartialText();
                    correction = "当前进行中项尚未结束。请继续执行或用 write_todos 记录结果并更新清单。";
                    continue;
                }
                response = AssistantMessage.builder().properties(response.getMetadata())
                        .parts(response.getParts().stream().filter(part ->
                                !(part instanceof org.springframework.ai.chat.messages.part.TextPart)).toList()).build();
            }
            state.appendMessage(response);
            // 模型返回后触发 Hook。
            hooks.after(hook -> hook.afterModel(state));

            // 取出刚追加的助手消息，判断是否需要继续调用工具。
            AssistantMessage reply = state.lastAssistant();
            if (!reply.hasToolCalls()) {
                // 模型未发起工具调用：本轮 ReAct 正常收敛，退出循环由 ChatRuntime 提交最终回复。
                return;
            }
            // 执行本轮工具调用批次；若触发 ask_user 或 startWorkFlow 暂停，会写回 pendingToolBatch 使循环自然终止。
            batches.execute(reply, result.options());
        }
    }
}
