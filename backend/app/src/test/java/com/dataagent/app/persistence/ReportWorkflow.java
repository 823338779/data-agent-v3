package com.dataagent.app.persistence;

import com.dataagent.model.agent.ToolCallRequestContext;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.runtime.workflow.AbstractWorkflowGraph;
import com.dataagent.runtime.workflow.WorkflowGraph;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.function.Supplier;

/** 仅在集成测试中由应用的组件扫描发现。 */
@Component
@Profile("workflow-discovery-test")
class ReportWorkflow extends AbstractWorkflowGraph {
    int builds;

    ReportWorkflow() {
        super("report", 1, "按用户选择的周期生成报表");
    }

    @Override
    protected void configure(WorkflowGraph graph, Supplier<ReactAgent.Builder> agents) {
        builds++;
        graph.addNode("period", ctx -> {
            String period = ctx.askHuman("period", new PendingQuestion("q-period", "t-period", "报表周期？", List.of())).text();
            ctx.data().put("result", ctx.toolContext().get(ToolCallRequestContext.SESSION_ID) + " 的报表周期为" + period);
        });
        graph.addEdge(WorkflowGraph.START, "period");
        graph.addEdge("period", WorkflowGraph.END);
    }
}
