package com.dataagent.model.persistence;

import com.dataagent.model.chat.PendingToolBatch;
import java.util.List;
import org.springframework.ai.chat.messages.Message;

/** 解码后的断点及清掉旧版内部 metadata 的工作消息。 */
public record RestoredToolBatch(List<Message> messages, PendingToolBatch batch) {}
