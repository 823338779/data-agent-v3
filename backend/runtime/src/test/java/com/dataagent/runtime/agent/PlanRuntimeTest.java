package com.dataagent.runtime.agent;

import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.UserAnswer;
import com.dataagent.runtime.workflow.WorkflowGraph;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.*;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.plan.*;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.hook.AgentHooks;
import com.dataagent.runtime.interceptor.ToolInterceptor;
import com.dataagent.runtime.plan.PlanState;
import com.dataagent.runtime.plan.PlanRules;
import com.dataagent.tool.workflow.StartWorkflowTool;
import com.dataagent.runtime.toolexecutor.ToolExecutor;
import com.dataagent.runtime.workflow.WorkflowRunner;
import com.dataagent.tool.chat.AskUserTool;
import com.dataagent.tool.plan.DelegateAgentTool;
import com.dataagent.tool.plan.WriteTodosTool;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.tool.execution.DefaultToolExecutionExceptionProcessor;
import reactor.core.publisher.Flux;

import static org.junit.jupiter.api.Assertions.*;

class PlanRuntimeTest {
    @Test
    void doesNotEscalateDraftAuthority() {
        workflowResult("保留草稿", false);
        assertEquals(0, executions.get());
    }

    @Test
    void looksUpTheOriginalCommitWithoutResubmitting() {
        workflowResult("UNKNOWN", false);
        assertEquals(1, executions.get());
    }

    @Test
    void rejectionDoesNotTriggerAnotherSubmission() {
        workflowResult("REJECTED", false);
        assertEquals(1, executions.get());
    }

    @Test
    void keepsCommittedResultWhenParentFails() {
        workflowResult("COMMITTED", true);
        assertEquals(1, executions.get());
    }

    private void workflowResult(String decision, boolean summaryFails) {
        tools.add(new NamedStubToolCallback("git_commit"));
        tools.add(new StartWorkflowTool(Map.of("demo", "审阅")));
        WorkflowGraph graph = new WorkflowGraph("demo", 1);
        graph.addNode("review", context -> {
            if ("保留草稿".equals(decision)) {
                context.businessData().put("result", decision);
                return;
            }
            if (context.pendingQuestion() == null) executions.incrementAndGet();
            if ("UNKNOWN".equals(decision)) {
                context.askHuman(new PendingQuestion("lookup", "查询原提交", List.of(), "lookup", List.of("lookupCommit")));
                context.businessData().put("result", "COMMITTED");
            } else {
                context.businessData().put("result", decision);
            }
        });
        graph.addEdge(WorkflowGraph.START, "review");
        graph.addEdge("review", WorkflowGraph.END);
        runtime = new ChatRuntime(Optional.of(agent), new WorkflowRunner(store, List.of(graph)));
        reply(create);
        reply(new ToolCall("dbt", "function", "startWorkFlow", """
                {"workflow":"demo","request":"核对审阅结果"}"""));
        reply(finish);
        if (!summaryFails) model.reply(new AssistantMessage("已核对审阅结果"));
        run("r1", null, "核对", null, null);
        if ("UNKNOWN".equals(decision)) {
            assertEquals(PlanStatus.WAITING_USER, store.progress.status());
            assertTrue(events.stream().noneMatch(e -> e.getEventType() == AgentEventType.TOOL_COMPLETED));
            QuestionReply reply = new QuestionReply("lookup", "lookupCommit", "r1");
            AgentState restored = store.restoreChat();
            store.progress = PlanRules.resume(store.progress, store.progress.version());
            PlanState.put(restored, store.progress);
            run("r2", restored, "查询", reply, store.workflow.withAnswer(new UserAnswer(reply, "查询", "2026-12-01T00:00:00Z")));
        }
        List<String> receipts = events.stream().filter(e -> e.getEventType() == AgentEventType.TOOL_COMPLETED)
                .map(e -> e.getToolCall().getResultText()).toList();
        assertEquals(List.of("UNKNOWN".equals(decision) ? "COMMITTED" : decision), receipts);
        assertEquals("COMPLETED", store.workflowStatus);
        assertEquals(summaryFails ? PlanStatus.STOPPED : PlanStatus.COMPLETED, store.progress.status());
    }

    @Test
    void preservesOrdinaryConversationAndExplicitDraftSubmission() {
        tools.add(new NamedStubToolCallback("git_commit"));
        model.reply(new AssistantMessage("回答"));
        run("r1", null, "净额是什么", null, null);
        model.reply(new AssistantMessage("这是方案"));
        run("r2", store.restoreChat(), "只讨论方案", null, null);
        reply(new ToolCall("submit", "function", "git_commit", "{}"));
        model.reply(new AssistantMessage("提交结果"));
        run("r3", store.restoreChat(), "请提交已有草稿", null, null);
        assertTrue(names(2).contains("git_commit"));
        assertTrue(events.stream().anyMatch(e -> e.getEventType() == AgentEventType.TOOL_COMPLETED
                && "submit".equals(e.getToolCall().getToolCallId())));
        assertTrue(events.stream().noneMatch(e -> e.getPlan() != null));
    }


    @Test void rejectsMismatchedGraph() {
        QuestionReply answer = new QuestionReply("q1", null, "r1");
        PendingQuestion question = new PendingQuestion("q1", "继续吗", List.of());
        WorkflowSnapshot wrong = WorkflowSnapshot.start("demo", 1, "run", Map.of()).withDirectQuestion(question)
                .withAnswer(new UserAnswer(answer, "是", "2026-12-01T00:00:00Z"));
        WorkflowGraph graph = new WorkflowGraph("demo", 1);
        graph.addNode("run", context -> executions.incrementAndGet());
        runtime = new ChatRuntime(Optional.of(agent), new WorkflowRunner(store, List.of(graph)));
        ToolCall call = new ToolCall("d", "function", "delegate_agent", """
                {"agent":"knowledge-analyst","task":"查口径"}""");
        AgentState state = new AgentState(List.of(AssistantMessage.builder().toolCalls(List.of(call)).build()));
        PlanState.put(state, new ExecutionPlan("plan-r1","r1",3,"查口径",PlanStatus.RUNNING,null,
                List.of(new PlanTodo("t1","核对",TodoStatus.IN_PROGRESS,null))));
        state.setPendingToolBatch(new PendingToolBatch(question,List.of(),List.of("delegate_agent"),"r1",1,wrong.instanceId()));
        store.progress = PlanState.current(state);
        run("r2", state, "是", answer, wrong);
        assertEquals(0, executions.get());
        assertEquals("WAITING", store.workflowStatus);
        assertEquals("r1", store.progress.waitingRunId());
    }

    @Test void keepsDelegationPrivate() {
        tools.add(new StartWorkflowTool(Map.of("demo","业务流程")));
        WorkflowGraph graph = new WorkflowGraph(DelegateAgentTool.WORKFLOW, 1);
        ReactAgent analyst = agent.forNodeWithTools(DelegateAgentTool.AGENT, Set.of("ask_user"));
        graph.addNode("step", context -> context.runAgent(analyst, "分析 {request}", "result"));
        graph.addEdge(WorkflowGraph.START, "step");
        graph.addEdge("step", WorkflowGraph.END);
        runtime = new ChatRuntime(Optional.of(agent), new WorkflowRunner(store, List.of(graph)));
        reply(create);
        reply(new ToolCall("d","function","delegate_agent","""
                {"agent":"knowledge-analyst","task":"独立任务"}"""));
        model.reply(new AssistantMessage("口径依据"));
        reply(finish);
        model.reply(new AssistantMessage("汇总"));
        run("r1", null, "仅父对话可见", null, null);
        assertEquals("独立任务", store.workflow.businessData().get("request"));
        assertEquals(List.of(2, 2), events.stream().filter(e -> e.getToolCall() != null
                && "d".equals(e.getToolCall().getToolCallId())).map(AgentEvent::getModelIteration).toList());
        assertEquals("口径依据", events.stream().map(AgentEvent::getToolCall).filter(Objects::nonNull)
                .filter(tool -> tool.getResultText() != null).findFirst().orElseThrow().getResultText());
        assertFalse(tools.get(tools.size()-1).getToolDefinition().inputSchema().contains(DelegateAgentTool.WORKFLOW));
        assertEquals(3, store.progress.version());
    }


    @Test void clearsOnlyAfterAcceptedUpdate() {
        AgentState state = new AgentState(List.of());
        PlanState.put(state, new ExecutionPlan("plan-r1","r1",3,"查口径",PlanStatus.RUNNING,null,
                List.of(new PlanTodo("t1","核对",TodoStatus.IN_PROGRESS,null))));
        PlanState.remember(state, new PlanFeedback("返工吗", "revise", "取消验证项"));
        reply(create);
        reply(finish);
        model.reply(new AssistantMessage("已更新"));
        run("r1", state, "继续", null, null);
        assertTrue(model.requests.get(1).getInstructions().toString().contains("取消验证项"));
        assertFalse(model.requests.get(2).getInstructions().toString().contains("取消验证项"));
        assertTrue(PlanState.feedback(state).isEmpty());
    }


    @Test void waitsWithoutClosingPlan() {
        reply(create);
        reply(new ToolCall("q", "function", "ask_user", "{\"question\":\"哪种口径？\"}"));
        run("r1", null, "核对", null, null);
        assertEquals("r1", store.progress.waitingRunId());
        assertEquals(PlanStatus.WAITING_USER, PlanState.current(store.checkpoint).status());
        AgentEvent last = events.get(events.size() - 1);
        assertEquals(AgentEventType.COMPLETED, last.getEventType());
        assertNotNull(last.getPendingQuestion());
        assertEquals(PlanStatus.WAITING_USER, events.stream().map(AgentEvent::getPlan).filter(Objects::nonNull)
                .reduce((a, b) -> b).orElseThrow().status());
    }

    @Test void commitsSummaryOnce() {
        reply(create);
        reply(finish);
        model.reply(new AssistantMessage("结果"));
        run("r1", null, "核对", null, null);
        assertNull(PlanState.current(store.checkpoint));
        assertEquals(PlanStatus.COMPLETED, store.progress.status());
        assertEquals(3L, store.progress.version());
    }

    @Test void keepsCompletedWorkflowOnSummaryFailure() {
        store.workflowStatus = "COMPLETED";
        reply(create);
        reply(finish);
        run("r1", null, "核对", null, null);
        assertEquals("COMPLETED", store.workflowStatus);
        assertEquals(PlanStatus.STOPPED, store.progress.status());
    }


    private List<String> names(int index) {
        org.springframework.ai.model.tool.ToolCallingChatOptions options =
                (org.springframework.ai.model.tool.ToolCallingChatOptions) model.requests.get(index).getOptions();
        return options.getToolCallbacks().stream().map(t -> t.getToolDefinition().name()).toList();
    }

    @Test void refusesEarlyTextThenFinishes() {
        reply(create);
        model.reply(new AssistantMessage("已经完成"));
        model.reply(AssistantMessage.builder().content("已全部完成").toolCalls(List.of(echo)).build());
        reply(finish);
        model.reply(new AssistantMessage("最终汇总"));
        run("r1", null, "核对", null, null);
        assertEquals(5, model.requests.size());
        assertFalse(events.stream().anyMatch(e -> "已经完成".equals(e.getText()) || "已全部完成".equals(e.getText())));
        assertEquals("最终汇总", store.answer.getText());
        assertTrue(model.requests.get(2).getInstructions().toString().contains("t1"));
        assertEquals(1, executions.get());
    }

    @Test void changesToolsPerTurn() {
        reply(create);
        reply(finish);
        model.reply(new AssistantMessage("总结"));
        run("r1", null, "核对", null, null);
        assertFalse(names(0).contains("delegate_agent"));
        assertTrue(names(1).contains("delegate_agent"));
        assertTrue(names(2).isEmpty());
    }

    @Test void survivesSummaryAndLimit() {
        AgentState state = new AgentState(List.of(new org.springframework.ai.chat.messages.SystemMessage("压缩后")));
        PlanState.put(state, new ExecutionPlan("plan-r1","r1",1,"核对",PlanStatus.RUNNING,null,
                List.of(new PlanTodo("t1","核对",TodoStatus.IN_PROGRESS,null))));
        for (int i = 0; i < 100; i++) model.reply(new AssistantMessage("错误收尾"));
        run("r1", state, "继续", null, null);
        assertTrue(model.requests.get(0).getInstructions().toString().contains("plan-r1"));
        assertEquals(ConversationRunStatus.ITERATION_LIMIT, store.status);
        assertFalse(state.messages().toString().contains("错误收尾"));
    }

    @Test void keepsNodesIndependent() {
        model.reply(new AssistantMessage("节点返回"));
        AgentState node = new AgentState(List.of(new org.springframework.ai.chat.messages.UserMessage("节点任务")));
        RunExecution execution = new RunExecution(identity, "s", "r1", Map.of(), events::add, store, null, null);
        agent.forNode("test").run(execution, node, null, null);
        assertTrue(Collections.disjoint(names(0), Set.of("write_todos", "delegate_agent", "startWorkFlow")));
        assertFalse(model.requests.get(0).getInstructions().toString().contains("write_todos"));
    }

    private final ScriptedChatModel model = new ScriptedChatModel();
    private final RecordingConversationStore store = new RecordingConversationStore();
    private final AccountIdentity identity = new AccountIdentity(UUID.randomUUID());
    private final List<AgentEvent> events = new ArrayList<>();
    private final AtomicInteger executions = new AtomicInteger();
    private final List<AgentTool> tools = new ArrayList<>(List.of(new WriteTodosTool(), new DelegateAgentTool(),
            new AskUserTool(), new NamedStubToolCallback("echo")));
    private final AgentHooks hooks = new AgentHooks(List.of());
    private final ToolInterceptor counter = (state, call, next) -> {
        if ("echo".equals(call.name())) executions.incrementAndGet();
        return next.apply(call);
    };
    private final ReactAgent agent = new ReactAgent("assistant", "规则", new ModelStreamCaller(model, List.of()), hooks,
            new ToolExecutor(new DefaultToolExecutionExceptionProcessor(false), hooks, List.of(counter)), tools::stream);
    private ChatRuntime runtime = new ChatRuntime(Optional.of(agent), new WorkflowRunner(store, List.of()));
    private boolean breakStream;
    private final ToolCall create = new ToolCall("create", "function", "write_todos", """
            {"goal":"查口径","todos":[{"id":"t1","title":"核对","status":"IN_PROGRESS"}]}""");
    private final ToolCall finish = new ToolCall("finish", "function", "write_todos", """
            {"planId":"plan-r1","todos":[{"id":"t1","title":"核对","status":"COMPLETED","note":"已核对"}]}""");
    private final ToolCall echo = new ToolCall("echo", "function", "echo", "{}");

    private void reply(ToolCall... calls) {
        model.reply(AssistantMessage.builder().toolCalls(List.of(calls)).build());
    }

    private void run(String runId, AgentState state, String input, QuestionReply reply, WorkflowSnapshot claimed) {
        RunExecution execution = new RunExecution(identity, "s", runId, Map.of(), event -> {
            events.add(event);
            if (event.getPlan() != null) {
                assertEquals(store.progress, event.getPlan());
                if (breakStream) throw new IllegalStateException("断线");
            }
        }, store, state, claimed);
        runtime.run(execution, input, reply);
    }

    @Test void rejectsMixedBatchBeforeAnyEffect() {
        reply(echo, create);
        model.reply(new AssistantMessage("纠正"));
        run("r1", null, "核对", null, null);
        assertEquals(0, executions.get());
        ToolResponseMessage result = (ToolResponseMessage) model.requests.get(1).getInstructions().stream()
                .filter(ToolResponseMessage.class::isInstance).findFirst().orElseThrow();
        assertEquals(2, result.getResults().size());
        assertTrue(result.getResults().stream().allMatch(r -> r.isError()));
    }

    @Test void storesBeforePublishing() {
        reply(create);
        reply(finish);
        model.reply(new AssistantMessage("总结"));
        run("r1", null, "核对", null, null);
        assertEquals(ConversationRunStatus.COMPLETED, store.status);
        assertEquals(1L, events.stream().filter(e -> e.getPlan() != null).findFirst().orElseThrow().getPlan().version());
        assertTrue(events.stream().noneMatch(e -> e.getToolCall() != null));
    }

    @Test void doesNotReplayOnBrokenSink() {
        breakStream = true;
        storesBeforePublishing();
        assertEquals(1L, store.writes.stream().filter(s -> s.startsWith("create/")).count());
    }

    @Test void noUpdateAfterFailedReceipt() {
        store.failOnReceipt = true;
        reply(create);
        run("r1", null, "核对", null, null);
        assertEquals(ConversationRunStatus.FAILED, store.status);
        assertTrue(events.stream().noneMatch(e -> e.getPlan() != null));
    }

    @Test void clearsPartialReasoningBeforePlanCorrectionRetry() {
        reply(create);
        model.reply(AssistantMessage.builder()
                .parts(List.of(ReasoningPart.of("被驳回轮次的思考"), TextPart.of("过早总结"))).build());
        AssistantMessage retryReasoning = AssistantMessage.builder()
                .parts(List.of(ReasoningPart.of("重试轮次的思考"))).build();
        model.replies.add(Flux.concat(
                Flux.just(new ChatResponse(List.of(new Generation(retryReasoning)))),
                Flux.error(new IllegalStateException("重试中断"))));

        run("r1", null, "核对", null, null);

        assertEquals(ConversationRunStatus.FAILED, store.status);
        assertEquals(List.of("重试轮次的思考"), store.answer.getParts().stream()
                .filter(ReasoningPart.class::isInstance).map(ReasoningPart.class::cast)
                .map(ReasoningPart::text).toList());
    }
}
