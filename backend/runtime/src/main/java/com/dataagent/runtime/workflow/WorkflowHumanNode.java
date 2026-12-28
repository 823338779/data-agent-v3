package com.dataagent.runtime.workflow;

import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.UserAnswer;
import java.util.function.BiConsumer;
import java.util.function.Function;

/** 首次进入生成待答问题并暂停，恢复时直接校验并消费用户答复的人工节点。 */
public record WorkflowHumanNode(Function<WorkflowNodeContext, PendingQuestion> questionFactory,
        BiConsumer<WorkflowNodeContext, UserAnswer> answerHandler) implements WorkflowNode {
}
