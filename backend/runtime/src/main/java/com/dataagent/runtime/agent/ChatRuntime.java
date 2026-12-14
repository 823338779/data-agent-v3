package com.dataagent.runtime.agent;

import com.dataagent.runtime.plan.PlanState;

import com.dataagent.model.plan.ExecutionPlan;

import com.dataagent.model.agent.AgentState;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.model.exception.ReactIterationLimitException;
import com.dataagent.model.exception.ToolScopeChangedException;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.runtime.workflow.WorkflowRunner;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.stereotype.Component;

/** 已受理聊天的唯一入口。工作流作为主 Agent 的可暂停工具执行，终态统一由主 Agent 提交。 */
@Slf4j
@Component
@RequiredArgsConstructor
public final class ChatRuntime {
    private final Optional<ReactAgent> chatAgent;
    private final WorkflowRunner workflows;

    public boolean configured() {
        return chatAgent.isPresent();
    }

    public void run(RunExecution runExecution, String userInput, QuestionReply reply) {
        // 取出本次 Run 的内存状态游标（包含恢复出来的 chatState 和受理时领取的 claimedWorkflow）。
        RunState runState = runExecution.state();
        // 通知前端本次 Run 已正式开始执行。
        runExecution.events().started();
        try {
            // 读取从上一轮已提交快照恢复的主对话状态；新会话时为 null。
            AgentState state = runState.chatState();
            // 获取主 Agent 实例；未配置模型时直接抛错进入异常收尾。
            ReactAgent agent = chatAgent.orElseThrow();
            if (state == null) {
                // 新会话首次发言：用主 Agent 的系统提示词初始化消息列表并挂回 RunState。
                state = new AgentState(List.of(new SystemMessage(agent.systemPrompt())));
                runState.initializeChatState(state);
            }
            // answer 仅在“恢复挂起的待答批次（ask_user 或 startWorkFlow）”时非空。
            UserAnswer answer = null;
            if (state.getPendingToolBatch() == null) {
                // 普通新一轮提问：直接将用户发言追加到主对话历史。
                state.appendMessage(new UserMessage(userInput));
            } else {
                // 续答场景：把前端传回的按钮/选项反馈与文本打包成 UserAnswer，交给 ToolBatchExecutor.resume 消费。
                publishPlan(runExecution, PlanState.current(state));
                answer = new UserAnswer(reply, userInput, Instant.now().toString());
            }
            // 统一进入主 Agent 的 ReAct 循环；若触发或恢复工作流，会在 ToolBatchExecutor 内部调用 workflows 驱动。
            agent.run(runExecution, state, answer, workflows);
            // 构造面向用户的公开助手回复：若主 Agent 或工作流中途暂停，则展示待答问题正文；否则展示主 Agent 最终汇总回复。
            AssistantMessage visible = visibleReply(state);
            // 在同一事务内落库公开助手消息、更新最新可恢复的 ChatCheckpoint，并将本次 Run 标为 COMPLETED。
            publishPlan(runExecution, runExecution.persistence().finishCompleted(runState, visible));
            // 读取最终的模型迭代轮次，供完成事件对齐前端消息分片。
            int iteration = runState.modelIteration();
            // 推送本轮完整正文事件，校正前端流式展示内容。
            runExecution.events().modelCompleted(iteration, visible.getText());
            // 推送 Run 完成事件：携带待答问题及对应挂起中的父工具调用 ID（如 startWorkFlow 的 callId），让前端保持工具卡片为 pending。
            runExecution.events().complete(iteration, visible.getText(), state.pendingQuestion(), pendingToolCallId(state));
        } catch (ReactIterationLimitException limit) {
            // 超过最大模型迭代次数：将 Run 及仍在 RUNNING/WAITING 的工作流标为 ITERATION_LIMIT（已 COMPLETED 的工作流不受影响）。
            publishPlan(runExecution, runExecution.persistence().finishIncomplete(runState, ConversationRunStatus.ITERATION_LIMIT, limit.getMessage()));
            // 通知前端本次运行达到迭代上限。
            runExecution.events().iterationLimit(runState.modelIteration());
        } catch (ToolScopeChangedException failure) {
            // 恢复挂起批次时发现剩余未执行工具的范围已发生变化。
            log.warn("对话运行异常：{}", failure.getClass().getSimpleName());
            String note = failure.getMessage();
            try {
                if (runState.claimedWorkflow() != null) {
                    // 若本次 Run 领取了工作流且尚未推进：将工作流归还为 WAITING 态供后续重试，仅把本次 Run 标为 FAILED。
                    publishPlan(runExecution, runExecution.persistence().rejectWorkflowResume(runState, runState.claimedWorkflow(), note));
                } else {
                    // 普通聊天批次工具范围变化：直接将本次 Run 标为 FAILED。
                    publishPlan(runExecution, runExecution.persistence().finishIncomplete(runState, ConversationRunStatus.FAILED, note));
                }
            } catch (RuntimeException storageFailure) {
                log.warn("写入失败终态异常：{}", storageFailure.getClass().getSimpleName());
            }
            // 向前端推送工具范围变更的错误提示。
            runExecution.events().error(runState.modelIteration(), note);
        } catch (RuntimeException failure) {
            // 捕获模型调用失败、工作流执行异常或存储故障等非预期异常。
            log.warn("对话运行异常：{}", failure.getClass().getSimpleName());
            String note = "本轮未完成，请检查模型或对话存储后重试。";
            try {
                // 写入 FAILED 终态并保留已有部分正文；若工作流此前已 completeWorkflow，则工作流维持 COMPLETED 不回退。
                publishPlan(runExecution, runExecution.persistence().finishIncomplete(runState, ConversationRunStatus.FAILED, note));
            } catch (RuntimeException storageFailure) {
                log.warn("写入失败终态异常：{}", storageFailure.getClass().getSimpleName());
            }
            // 向前端推送通用失败事件。
            runExecution.events().error(runState.modelIteration(), note);
        }
    }

    private void publishPlan(RunExecution execution, ExecutionPlan progress) {
        if (progress != null) execution.events().planUpdated(execution.state().modelIteration(), progress);
    }

    /** 提问只展示正文，断点内仍保留原始调用批次。 */
    private AssistantMessage visibleReply(AgentState state) {
        // 取出主对话中最后一条助手消息（可能是最终汇总正文，也可能是包含 ask_user/startWorkFlow 调用的批次消息）。
        AssistantMessage reply = state.lastAssistant();
        // 检查当前是否处于挂起等待用户回复的状态。
        PendingQuestion question = state.pendingQuestion();
        if (question == null) {
            // 未挂起：直接返回主 Agent 生成的最终汇总回复。
            return reply;
        } else {
            // 已挂起：若发起工具调用前模型说过一段引导语，则换行拼接待答问题正文一并展示。
            String prefix = reply.getText().isBlank() ? "" : reply.getText() + "\n";
            return new AssistantMessage(prefix + question.questionText());
        }
    }

    /** 解析当前挂起批次对应的父工具调用 ID（ask_user 或 startWorkFlow）。 */
    private String pendingToolCallId(AgentState state) {
        // 未挂起时返回 null，前端收到 COMPLETED 后不再保留任何 pending 工具卡片。
        PendingToolBatch pending = state.getPendingToolBatch();
        if (pending == null) {
            return null;
        }
        // 已完成前缀长度恰好指向当前暂停的那个工具调用（ask_user 或 startWorkFlow），取其原始调用 ID 返回给前端。
        return state.lastAssistant().getToolCalls().get(pending.completedReceipts().size()).id();
    }
}
