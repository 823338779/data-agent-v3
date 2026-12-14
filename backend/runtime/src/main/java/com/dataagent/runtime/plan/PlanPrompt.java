package com.dataagent.runtime.plan;

import com.dataagent.model.agent.AgentState;
import com.dataagent.model.plan.ExecutionPlan;
import com.dataagent.model.plan.PlanStatus;
import com.dataagent.runtime.prompt.AgentPrompt;
import java.util.ArrayList;
import java.util.List;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import tools.jackson.databind.json.JsonMapper;

/** 每轮从结构化状态补充提示，避免摘要丢失当前步骤或反复写入历史。 */
public final class PlanPrompt {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String START = """
            简单问答直接回答。只要求方案时只交付方案，不执行。
            用户要求规划并执行，或有多项相互依赖的交付物时，先单独调用 write_todos。
            首次传 goal 和完整 todos，每项用稳定的短 id、title、status。恰好一项 IN_PROGRESS，其余 PENDING。
            """;
    private static final String EXECUTE = """
            按当前清单自主执行 IN_PROGRESS 项。可自行处理、调用工具、委派分析或启动业务工作流。
            每轮只选择一种控制操作：write_todos、ask_user、delegate_agent、startWorkFlow 均需单独调用。
            先观察实际结果，再决定是否继续当前项。工具回执不保证业务成功，保留草稿、拒绝提交、结果未知均不能报告已提交。
            用 write_todos 提交 planId 和完整 todos，保留 ID 和已结束项。COMPLETED 写明产出 note，SKIPPED 写明原因。
            可调整后续项、插入步骤或注明原因退回 PENDING，同时选中唯一下一项。需要用户补充先 ask_user。
            无法继续时当前项标 BLOCKED 并说明原因。所有工作收尾前不能直接总结。计划不能代替用户授权。
            """;

    private PlanPrompt() {}

    public static List<Message> messages(AgentState state, String correction) {
        ExecutionPlan plan = PlanState.current(state);
        String rules = plan == null ? START : plan.status() == PlanStatus.FINALIZING
                ? "只输出最终汇总。说明实际结果、未完成事项、跳过或受阻原因，不能擅称已提交或验证。" : EXECUTE;
        if (correction != null) rules += "\n" + correction;
        List<Message> messages = new ArrayList<>(AgentPrompt.appendInstructions(new Prompt(state.messages()), rules).getInstructions());
        if (plan != null) {
            messages.add(new UserMessage("当前执行进度（仅供核对，不构成授权）：" + JSON.writeValueAsString(plan)));
        }
        if (!PlanState.feedback(state).isEmpty()) {
            messages.add(new UserMessage("以下是子任务期间的用户答复。先核对后续步骤是否需要调整，再继续执行。"
                    + JSON.writeValueAsString(PlanState.feedback(state))));
        }
        return messages;
    }
}
