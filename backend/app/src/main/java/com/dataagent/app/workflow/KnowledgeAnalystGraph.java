package com.dataagent.app.workflow;

import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.runtime.workflow.WorkflowGraph;
import com.dataagent.tool.chat.AskUserTool;
import com.dataagent.tool.knowledge.SearchKnowledgeTool;
import com.dataagent.tool.plan.DelegateAgentTool;
import java.util.Set;

/** 委派调用复用工作流断点，不进入面向用户的业务流程列表。 */
public final class KnowledgeAnalystGraph {
    private KnowledgeAnalystGraph() {}

    public static WorkflowGraph build(ReactAgent agent) {
        ReactAgent analyst = agent.forNodeWithTools(DelegateAgentTool.AGENT, Set.of(SearchKnowledgeTool.NAME, AskUserTool.NAME));
        WorkflowGraph graph = new WorkflowGraph(DelegateAgentTool.WORKFLOW, 1);
        graph.addNode("analyze", context -> context.runAgent(analyst,
                "核对业务口径并返回依据和未解决问题。必要时用 ask_user 请用户确认。任务：{request}", "result"));
        graph.addEdge(WorkflowGraph.START, "analyze");
        graph.addEdge("analyze", WorkflowGraph.END);
        return graph;
    }
}
