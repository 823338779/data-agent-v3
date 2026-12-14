package com.dataagent.runtime.workflow;

import com.dataagent.tool.plan.DelegateAgentTool;

import com.dataagent.model.tool.StartWorkflowResult;
import com.dataagent.model.workflow.WorkflowExecutionResult;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.agent.RunExecution;
import com.dataagent.runtime.agent.RunState;
import com.dataagent.runtime.persistence.ConversationStore;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;

/** 负责工作流实例的启动、恢复与逐节点推进，不修改公开聊天状态、不提交 Run 终态。 */
@RequiredArgsConstructor
public final class WorkflowRunner {
    private final ConversationStore store;
    private final List<WorkflowGraph> graphs;

    /** 启动一个新的工作流实例并推进到暂停点或终点。 */
    public WorkflowExecutionResult start(RunExecution runExecution, StartWorkflowResult start) {
        RunState runState = runExecution.state();
        // 按名称查找当前运行已注册的最新版本工作流图定义。
        WorkflowGraph graph = graphs.stream()
                .filter(candidate -> candidate.workflowName().equals(start.workflowName()))
                .reduce((previous, current) -> current)
                .orElseThrow(() -> new IllegalStateException("请选择当前运行已注册的工作流"));
        // 从主对话中提取最近一条用户原文，并与主 Agent 提炼的 confirmedRequest 拼成工作流初始请求。
        String userInput = runState.chatState().messages().stream()
                .filter(UserMessage.class::isInstance)
                .reduce((previous, latest) -> latest)
                .map(Message::getText)
                .orElse("");
        String request = DelegateAgentTool.WORKFLOW.equals(start.workflowName())
                ? start.confirmedRequest() : userInput + "\n已确认的对话上下文：" + start.confirmedRequest();
        // 基于图定义构造入口节点的初始快照。
        WorkflowSnapshot initial = graph.start(Map.of("request", request));
        // 在独立事务中创建 RUNNING 态工作流实例并绑定到当前 Run。
        WorkflowSnapshot current = store.startWorkflow(runState.identity(), runState.sessionId(), runState.runId(), initial);
        // 标记进入工作流驱动期（开启子节点流式屏蔽与写记忆禁用）。
        runState.enterWorkflow(current);
        try {
            // 逐节点推进直到暂停等待用户或到达 END。
            return drive(runExecution);
        } finally {
            // 无论暂停、完成还是抛异常，退出驱动期时必须恢复 inWorkflow() == false，确保主 Agent 正常输出与收尾。
            runState.exitWorkflow();
        }
    }

    /** 恢复本 Run 已领取的工作流实例并推进到下一个暂停点或终点。 */
    public WorkflowExecutionResult resume(RunExecution runExecution, String workflowInstanceId) {
        RunState runState = runExecution.state();
        // 校验并取出受理事务中已行锁领取的 WAITING->RUNNING 快照（此时已携带本次 UserAnswer）。
        WorkflowSnapshot claimed = runState.requireClaimedWorkflow(workflowInstanceId);
        // 标记进入工作流驱动期。
        runState.enterWorkflow(claimed);
        try {
            // 从上次暂停的节点继续推进。
            return drive(runExecution);
        } finally {
            // 退出驱动期，把流式输出和完整工具权限还给主 Agent。
            runState.exitWorkflow();
        }
    }

    private WorkflowExecutionResult drive(RunExecution runExecution) {
        RunState runState = runExecution.state();
        WorkflowSnapshot snapshot = runState.workflow();
        // 按实例绑定的工作流名称与定义版本精确匹配对应的图定义，防止热更新版本错位。
        WorkflowGraph graph = graphs.stream()
                .filter(candidate -> candidate.workflowName().equals(snapshot.workflowName())
                        && candidate.definitionVersion() == snapshot.definitionVersion())
                .findFirst().orElseThrow(() -> new IllegalStateException("工作流定义版本不可用："
                        + snapshot.workflowName() + "@" + snapshot.definitionVersion()));
        while (true) {
            // 读取当前节点快照并执行当前节点：正常完成时 next 指向下一个节点（或 END）；中途暂停时 next 仍停留在当前节点并携带待答问题。
            WorkflowSnapshot current = runState.workflow();
            WorkflowSnapshot next = graph.step(current, runExecution);
            if (next.pendingQuestion() != null) {
                // 节点需要用户交互（askHuman 或子 Agent ask_user）：先独立落库为 WAITING，再将暂停信号交回 ToolBatchExecutor。
                store.pauseWorkflow(runState.identity(), runState.runId(), current, next);
                // 工作流状态已成功持久化，清除待归还的领取快照引用。
                runState.clearClaimedWorkflow();
                return WorkflowExecutionResult.paused(next.instanceId(), next.pendingQuestion());
            }
            if (WorkflowGraph.END.equals(next.nodeId())) {
                // 工作流已走到终点：先独立落库为 COMPLETED（后续主 Agent 汇总即使失败也不会回退此状态），再把结果交回主 Agent。
                store.completeWorkflow(runState.identity(), runState.runId(), current, next);
                runState.clearClaimedWorkflow();
                return WorkflowExecutionResult.completed((String) next.businessData().get("result"));
            }
            // 普通中间节点完成：提交新版本 RUNNING 快照并继续推进下一个节点。
            WorkflowSnapshot saved = store.advanceWorkflow(runState.identity(), runState.runId(), current, next);
            // 已向前推进产生副作用，清除待归还引用。
            runState.clearClaimedWorkflow();
            // 用存储层返回的新版本号快照更新内存游标，供下一次乐观锁比对。
            runState.advanceWorkflow(saved);
        }
    }
}
