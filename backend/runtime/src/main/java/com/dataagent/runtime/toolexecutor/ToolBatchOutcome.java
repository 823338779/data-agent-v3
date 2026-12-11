package com.dataagent.runtime.toolexecutor;

import java.util.List;

import com.dataagent.model.chat.PendingQuestion;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;

/** 工具批次执行后的显式控制流结果，替代异常驱动的控制信号。 */
public sealed interface ToolBatchOutcome {

    /** 批次内全部工具均已执行并提交回执。 */
    record Completed(List<ToolResultPart> completedReceipts) implements ToolBatchOutcome {
        /** 冻结已完成回执列表。 */
        public Completed {
            completedReceipts = List.copyOf(completedReceipts);
        }
    }

    /** 遇到 ask_user 工具，暂停批次等待用户输入，保留此前已提交的回执。 */
    record AwaitingUserInput(
            AssistantMessage.ToolCall call,
            PendingQuestion pendingQuestion,
            List<ToolResultPart> completedReceipts) implements ToolBatchOutcome {
        /** 冻结暂停前已提交的前序回执列表。 */
        public AwaitingUserInput {
            completedReceipts = List.copyOf(completedReceipts);
        }
    }

    /** 遇到 startWorkFlow 工具，移交当前 Run 给指定工作流，保留此前已提交的回执。 */
    record WorkflowHandoff(
            AssistantMessage.ToolCall call,
            String workflowName,
            String confirmedRequest,
            List<ToolResultPart> completedReceipts) implements ToolBatchOutcome {
        /** 冻结交接前已提交的前序回执列表。 */
        public WorkflowHandoff {
            completedReceipts = List.copyOf(completedReceipts);
        }
    }
}
