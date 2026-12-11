package com.dataagent.model.workflow;

import com.dataagent.model.chat.QuestionReply;

public record WorkflowUserAnswer(QuestionReply questionReply, String answerText, String receivedAt) {}
