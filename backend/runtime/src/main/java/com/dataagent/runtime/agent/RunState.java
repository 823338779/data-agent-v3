package com.dataagent.runtime.agent;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentState;
import com.dataagent.model.workflow.WorkflowSnapshot;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import lombok.Getter;
import lombok.experimental.Accessors;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.MessagePart;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.messages.part.TextPart;

/** 保存已受理 Run 的内存状态和游标，不写库、不发事件。 */
@Accessors(fluent = true)
public final class RunState {
    /** 本次受理的账号身份，后续写入用它校验归属。 */
    @Getter private final AccountIdentity identity;
    /** 所属会话的稳定标识；同一会话的续答不会更换它。 */
    @Getter private final String sessionId;
    /** 本次受理的执行标识；续答会获得新的 Run ID。 */
    @Getter private final String runId;
    /** 受理时准备的本轮工具上下文。 */
    @Getter private final Map<String, Object> toolContext;
    /** 本 Run 下一条公开消息的写入序号。 */
    @Getter private int nextSequence = 1;
    /** 本 Run 当前模型轮次。 */
    @Getter private int modelIteration;
    private final StringBuffer partialText = new StringBuffer();
    private final StringBuffer partialReasoning = new StringBuffer();
    /** 已恢复的聊天上下文；新会话在进入模型循环前初始化。 */
    @Getter private AgentState chatState;
    /** 受理时领取、待本次 Run 恢复的工作流快照；在真正进入 WorkflowRunner.drive 前不代表 inWorkflow()。 */
    @Getter private WorkflowSnapshot claimedWorkflow;
    /** 当前正在工作流节点内执行的活动快照；仅在 WorkflowRunner.enterWorkflow 与 exitWorkflow 之间非空。 */
    @Getter private WorkflowSnapshot workflow;

    /** dbt 工作流失去 ODS 来源后，父批次也须停止操作。仅本次 Run 有效。 */
    @Getter private boolean odsStopped;

    public void stopForOds() {
        odsStopped = true;
    }

    /** 从刚受理的 Run 建立内存状态。 */
    public RunState(AccountIdentity identity, String sessionId, String runId, Map<String, Object> toolContext,
            AgentState chatState, WorkflowSnapshot claimedWorkflow) {
        this.identity = identity;
        this.sessionId = sessionId;
        this.runId = runId;
        this.toolContext = toolContext;
        this.chatState = chatState;
        // 仅暂存已领取快照，保持 workflow == null，确保主 Agent 进入时仍具备完整工具权限与流式输出能力。
        this.claimedWorkflow = claimedWorkflow;
    }

    /** 没有可恢复的聊天快照时，在第一次调用模型前装入初始状态。 */
    void initializeChatState(AgentState chatState) {
        this.chatState = chatState;
    }

    /** 判断当前是否正处于工作流节点执行期（用于屏蔽子节点流式正文与禁用记忆写工具）。 */
    public boolean inWorkflow() {
        return workflow != null;
    }

    /** 校验并返回受理时领取的工作流快照；在推进或落库前保留引用，便于范围校验失败时归还待答。 */
    public WorkflowSnapshot requireClaimedWorkflow(String instanceId) {
        if (claimedWorkflow == null || !claimedWorkflow.instanceId().equals(instanceId)) {
            throw new IllegalStateException("未找到待恢复的工作流实例：" + instanceId);
        }
        return claimedWorkflow;
    }

    /** 工作流成功推进、暂停或完成后清除待归还引用。 */
    public void clearClaimedWorkflow() {
        claimedWorkflow = null;
    }

    /** 进入工作流驱动期，切换 inWorkflow() 为 true。 */
    public void enterWorkflow(WorkflowSnapshot workflow) {
        this.workflow = workflow;
    }

    /** 退出工作流驱动期，切换 inWorkflow() 为 false，恢复主 Agent 的流式输出与完整工具范围。 */
    public void exitWorkflow() {
        this.workflow = null;
    }

    /** 节点推进事务成功后同步存储层返回的新版本快照。 */
    public void advanceWorkflow(WorkflowSnapshot saved) {
        workflow = saved;
    }

    /** 在调用模型前推进并返回本次调用的轮次。 */
    int nextModelIteration() {
        return ++modelIteration;
    }

    /** 公开消息或回执写入成功后推进序号。 */
    public void advanceSequence() {
        nextSequence++;
    }

    /** 缓存已公开的思考过程增量，失败时可保存已有思考。 */
    void appendPartialReasoning(String text) {
        partialReasoning.append(text);
    }

    /** 缓存已公开的正文增量，失败时可保存已有正文。 */
    void appendPartialText(String text) {
        partialText.append(text);
    }

    /** 完整助手消息写入成功后清理同一段流式缓存。 */
    public void clearPartialText() {
        partialText.setLength(0);
        partialReasoning.setLength(0);
    }

    /** 收尾时读取尚未写入的公开思考与正文，不清除缓存。 */
    AssistantMessage partialAssistantMessage() {
        if (partialReasoning.isEmpty() && partialText.isEmpty()) {
            return null;
        }
        List<MessagePart> parts = new ArrayList<>(2);
        if (!partialReasoning.isEmpty()) {
            parts.add(ReasoningPart.of(partialReasoning.toString()));
        }
        if (!partialText.isEmpty()) {
            parts.add(TextPart.of(partialText.toString()));
        }
        return AssistantMessage.builder().parts(parts).build();
    }
}
