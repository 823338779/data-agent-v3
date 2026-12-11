package com.dataagent.model.workflow;

import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.workflow.WorkflowReactState;

/** 节点内 ReAct 子循环的返回结果：完成时含 answerText，暂停时含 activeReactState 与 pendingQuestion。 */
public record ReactNodeOutcome(String answerText, WorkflowReactState activeReactState, PendingQuestion pendingQuestion) {}
