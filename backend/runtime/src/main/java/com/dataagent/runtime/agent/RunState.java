package com.dataagent.runtime.agent;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentState;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.helper.ConversationTranscript;
import java.util.Map;
import lombok.Getter;
import lombok.experimental.Accessors;
import org.springframework.ai.chat.messages.AssistantMessage;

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
    /** 已恢复的聊天上下文；新会话在进入模型循环前初始化。 */
    @Getter private AgentState chatState;
    /** 已绑定的工作流快照；普通聊天未绑定工作流。 */
    @Getter private WorkflowSnapshot workflow;

    /** 从刚受理的 Run 建立内存状态。 */
    public RunState(AccountIdentity identity, String sessionId, String runId, Map<String, Object> toolContext,
            AgentState chatState, WorkflowSnapshot workflow) {
        this.identity = identity;
        this.sessionId = sessionId;
        this.runId = runId;
        this.toolContext = toolContext;
        this.chatState = chatState;
        this.workflow = workflow;
    }

    /** 没有可恢复的聊天快照时，在第一次调用模型前装入初始状态。 */
    void initializeChatState(AgentState chatState) {
        this.chatState = chatState;
    }

    /** 判断本 Run 是否绑定了工作流，不代表实例已到达终点。 */
    public boolean inWorkflow() {
        return workflow != null;
    }

    /** 启动或恢复工作流后同步当前快照和游标；首次接管保留独立的聊天状态副本。 */
    public void enterWorkflow(WorkflowSnapshot workflow, int nextSequence, int modelIteration) {
        if (!inWorkflow()) chatState = ConversationTranscript.copyChatState(chatState);
        this.workflow = workflow;
        this.nextSequence = nextSequence;
        this.modelIteration = modelIteration;
    }

    /** 节点推进事务成功后同步存储层返回的快照。 */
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

    /** 缓存已公开的正文增量，失败时可保存已有正文。 */
    void appendPartialText(String text) {
        partialText.append(text);
    }

    /** 完整助手消息写入成功后清理同一段流式缓存。 */
    public void clearPartialText() {
        partialText.setLength(0);
    }

    /** 收尾时读取尚未写入的公开正文，不清除缓存。 */
    AssistantMessage partialAssistantMessage() {
        return partialText.isEmpty() ? null : new AssistantMessage(partialText.toString());
    }
}
