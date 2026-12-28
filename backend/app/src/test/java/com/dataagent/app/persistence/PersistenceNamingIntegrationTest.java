package com.dataagent.app.persistence;

import com.dataagent.tool.plan.WriteTodosTool;
import com.dataagent.tool.plan.DelegateAgentTool;
import com.dataagent.app.workflow.KnowledgeAnalystGraph;

import com.alibaba.fastjson2.JSON;
import com.dataagent.model.knowledge.KnowledgeDocumentVersion;
import com.dataagent.model.knowledge.KnowledgeSyncTarget;
import com.dataagent.persistence.entity.KnowledgeDocumentSourceEntity;
import com.dataagent.app.workflow.DbtModelingWorkflow;
import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.knowledge.KnowledgeSearchHit;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.tool.git.GitCommitTool;
import com.dataagent.tool.git.GitToolContext;
import com.dataagent.tool.git.GitDiscardTool;
import com.dataagent.tool.git.GitEditTool;
import com.dataagent.tool.knowledge.SearchKnowledgeTool;
import com.dataagent.tool.workflow.StartWorkflowTool;
import com.dataagent.app.knowledge.FeishuKnowledgeService;
import com.dataagent.app.knowledge.FeishuReadException;
import com.dataagent.app.knowledge.FeishuSyncTransactions;
import com.dataagent.app.knowledge.FeishuSyncScheduler;
import com.dataagent.app.knowledge.KnowledgeBaseService;
import com.dataagent.app.knowledge.KnowledgeConflictException;
import com.dataagent.app.knowledge.KnowledgeNotFoundException;
import com.dataagent.app.knowledge.MarkdownDocumentChunker;
import com.dataagent.app.knowledge.RecordingIndexStore;
import com.dataagent.app.knowledge.TestFeishuDocumentClient;
import com.dataagent.model.knowledge.KnowledgeDocumentDetail;
import com.dataagent.model.knowledge.KnowledgeSyncOutcome;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.springframework.dao.DuplicateKeyException;
import com.dataagent.app.account.AccountService;
import com.dataagent.app.api.ChatService;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentToolCall;
import com.dataagent.model.agent.AgentEventType;
import com.dataagent.model.agent.AgentState;
import com.dataagent.model.api.ChatRequest;
import com.dataagent.model.config.ChatProperties;
import com.dataagent.persistence.entity.OdsDataSourceEntity;
import com.dataagent.model.ods.*;
import com.dataagent.model.account.AccountException;
import com.dataagent.app.ods.OdsSourceService;


import com.dataagent.app.ods.StarRocksFixture;
import com.dataagent.runtime.interceptorImpl.OdsContextInterceptor;
import com.dataagent.tool.ods.OdsListTablesTool;
import com.dataagent.tool.ods.OdsDescribeTableTool;
import com.dataagent.tool.ods.OdsQuerySqlTool;
import com.dataagent.tool.git.GitChangeSetService;
import com.dataagent.tool.git.GitRepositoryFactory;
import com.dataagent.tool.git.GitBeginEditTool;
import com.dataagent.tool.git.GitListTool;
import com.dataagent.tool.git.GitReadTool;
import com.dataagent.tool.git.GitDiffTool;
import com.dataagent.tool.git.GiteaClient;
import com.dataagent.persistence.entity.UserAccountEntity;
import com.dataagent.persistence.entity.UserRepositoryConfigEntity;
import com.dataagent.persistence.entity.WorkflowInstanceEntity;
import com.dataagent.model.git.GitFileChange;
import com.dataagent.model.memory.MemoryItem;
import com.dataagent.model.memory.MemoryDeleteArguments;
import com.dataagent.model.memory.MemorySearchResponse;
import com.dataagent.model.memory.MemorySnapshot;
import com.dataagent.model.memory.MemoryUpsertArguments;
import com.dataagent.model.memory.MemoryWriteResponse;
import com.dataagent.model.exception.StaleQuestionReplyException;
import com.dataagent.runtime.agent.RunExecution;
import com.dataagent.tool.chat.AskUserTool;
import com.dataagent.tool.memory.MemoryDeleteTool;
import com.dataagent.tool.memory.MemorySearchTool;
import com.dataagent.tool.memory.MemoryUpsertTool;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.dao.DataAccessException;
import org.springframework.transaction.support.TransactionTemplate;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import com.dataagent.model.persistence.ConversationRunStatus;
import com.dataagent.model.persistence.ConversationHistoryView;
import com.dataagent.app.AgentApplication;
import com.dataagent.app.PostgresConversationStore;
import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.PendingToolBatch;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.runtime.helper.ConversationTranscript;
import com.dataagent.runtime.agent.ChatRuntime;
import com.dataagent.runtime.agent.ModelStreamCaller;
import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.runtime.hook.AgentHooks;
import com.dataagent.runtime.interceptor.ModelInterceptor;
import com.dataagent.runtime.toolexecutor.ToolExecutor;
import com.dataagent.runtime.workflow.WorkflowRunner;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import reactor.core.publisher.Flux;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import com.dataagent.model.git.GitChangeSet;
import com.dataagent.model.plan.*;
import com.dataagent.runtime.plan.PlanRules;
import com.dataagent.runtime.plan.PlanState;
import com.dataagent.model.git.GitChangeSetRepository;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.persistence.service.*;
import com.dataagent.runtime.persistence.ConversationStore;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.stream.LongStream;
import java.util.stream.Stream;
import javax.sql.DataSource;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import static org.junit.jupiter.api.Assertions.*;

@EnabledIfSystemProperty(named = "naming.db.tests", matches = "true")
class PersistenceNamingIntegrationTest {

    @Test
    void runsPlanAcrossAnalystAndDbtReview() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        String input = "核对口径，修改并审阅模型，列出验证项";
        List<AgentEvent> events = new ArrayList<>();
        RunExecution first = planTurn(owner, session, input, null, events);
        String id = "plan-" + first.state().runId();
        GitChangeSet draft = new GitChangeSet();
        draft.setChangeSetId(UUID.randomUUID().toString());
        draft.setSessionId(session);
        draft.setRepositoryName("repo");
        draft.setBranchName("main");
        draft.setBaseCommitSha("base");
        draft.getFileChangesByPath().put("model.sql", new GitFileChange(null, null, "select 1"));
        bean(GitChangeSetRepository.class).save(owner.userId(), draft);

        Queue<AssistantMessage> script = new ArrayDeque<>(List.of(
                toolCall("create", "write_todos", """
                        {"goal":"修改模型","todos":[{"id":"t1","title":"核对口径","status":"IN_PROGRESS"},
                        {"id":"t2","title":"修改并审阅模型","status":"PENDING"},
                        {"id":"t3","title":"列出验证项","status":"PENDING"}]}"""),
                delegate(), toolCall("q1", "ask_user", """
                        {"question":"确认净额口径？"}"""),
                new AssistantMessage("按净额"),
                toolCall("next", "write_todos", """
                        {"planId":"%s","todos":[{"id":"t1","title":"核对口径","status":"COMPLETED","note":"按净额"},
                        {"id":"t2","title":"修改并审阅模型","status":"IN_PROGRESS"},
                        {"id":"t3","title":"列出验证项","status":"PENDING"}]}""".formatted(id)),
                toolCall("dbt", "startWorkFlow", """
                        {"workflow":"dbt-modeling","request":"按净额修改模型"}"""),
                new AssistantMessage("需求"), new AssistantMessage("dbt 内部计划"), new AssistantMessage("初稿"),
                new AssistantMessage("修改日期"), new AssistantMessage("修改粒度"),
                toolCall("finish", "write_todos", """
                        {"planId":"%s","todos":[{"id":"t1","title":"核对口径","status":"COMPLETED","note":"按净额"},
                        {"id":"t2","title":"修改并审阅模型","status":"COMPLETED","note":"保留草稿"},
                        {"id":"t3","title":"列出验证项","status":"SKIPPED","note":"用户取消"}]}""".formatted(id)),
                new AssistantMessage("保留草稿，未提交")));
        List<String> rootInstructions = new ArrayList<>();
        List<String> analyst = new ArrayList<>();
        AtomicInteger searches = new AtomicInteger();
        scriptedPlan(script, analyst, searches, rootInstructions).run(first, input, null);
        List<String> inputs = List.of("按净额", "改用支付日期，最后不用列验证项", "修改粒度", "保留草稿");
        List<String> actions = List.of("", "revise", "revise", "keepDraft");
        for (int i = 0; i < inputs.size(); i++) {
            AgentState checkpoint = latestState(owner, session);
            ExecutionPlan waiting = PlanState.current(checkpoint);
            assertEquals(PlanStatus.WAITING_USER, waiting.status());
            assertEquals(TodoStatus.IN_PROGRESS, waiting.todos().get(i == 0 ? 0 : 1).status());
            if (i > 0) {
                WorkflowSnapshot dbt = bean(WorkflowInstanceStore.class).findWaiting(owner.userId(), session).orElseThrow();
                assertEquals("dbt 内部计划", dbt.businessData().get("plan"));
                assertTrue(checkpoint.pendingQuestion().allowedActions().contains("commit"));
            }
            QuestionReply answer = new QuestionReply(checkpoint.pendingQuestion().toolCallId(),
                    i == 0 ? null : actions.get(i), waiting.waitingRunId());
            RunExecution next = planTurn(owner, session, inputs.get(i), answer, events);
            scriptedPlan(script, analyst, searches, rootInstructions).run(next, inputs.get(i), answer);
            assertEquals(AgentEventType.COMPLETED, events.get(events.size() - 1).getEventType());
        }
        assertTrue(script.isEmpty());
        assertTrue(rootInstructions.stream().anyMatch(text -> text.contains("最后不用列验证项")
                && text.contains("请审阅本次 dbt 建模草稿") && text.contains("keepDraft")));
        assertFalse(rootInstructions.stream().anyMatch(text -> text.contains("**完整修改集**")));
        List<ExecutionPlan> plans = events.stream().filter(e -> e.getEventType() == AgentEventType.PLAN_UPDATED)
                .map(AgentEvent::getPlan).toList();
        ExecutionPlan lastPlan = plans.get(plans.size() - 1);
        assertEquals(1L, plans.stream().map(ExecutionPlan::planId).distinct().count());
        assertEquals(PlanStatus.PARTIAL, lastPlan.status());
        assertEquals(LongStream.rangeClosed(1, 12).boxed().toList(), plans.stream().map(ExecutionPlan::version).toList());
        com.dataagent.model.api.ConversationHistoryResponse history = bean(ChatService.class).history(owner, session).orElseThrow();
        ExecutionPlan historyPlan = history.messages().get(1).plan();
        assertEquals(lastPlan, historyPlan);
        assertFalse(JsonMapper.builder().build().writeValueAsString(historyPlan).contains("最后不用列验证项"));
        List<AgentToolCall> receipts = events.stream().filter(e -> e.getEventType() == AgentEventType.TOOL_COMPLETED)
                .map(AgentEvent::getToolCall).toList();
        assertEquals(1L, receipts.stream().filter(t -> "d1".equals(t.getToolCallId())).count());
        List<AgentToolCall> workflowReceipts = receipts.stream().filter(t -> "dbt".equals(t.getToolCallId())).toList();
        assertEquals(1, workflowReceipts.size());
        assertTrue(workflowReceipts.get(0).getResultText().contains("已保留草稿"));
        assertFalse(events.stream().anyMatch(e -> e.getToolCall() != null && "git_commit".equals(e.getToolCall().getToolName())));
    }

    private ChatRuntime scriptedPlan(Queue<AssistantMessage> responses, List<String> analystPrompts, AtomicInteger searches) {
        return scriptedPlan(responses, analystPrompts, searches, new ArrayList<>());
    }

    private ChatRuntime scriptedPlan(Queue<AssistantMessage> responses, List<String> analystPrompts,
            AtomicInteger searches, List<String> rootInstructions) {
        ModelInterceptor scripted = (identity, state, tools, attrs, prompt, next) -> {
            if (tools.containsKey("write_todos")) {
                prompt.getInstructions().stream().filter(UserMessage.class::isInstance)
                        .map(Message::getText).forEach(rootInstructions::add);
            }
            if (tools.keySet().equals(Set.of("ask_user", "search_knowledge"))) {
                analystPrompts.add(prompt.getInstructions().toString());
            }
            return Flux.just(new ChatResponse(List.of(new Generation(responses.remove()))));
        };
        SearchKnowledgeTool knowledge = new SearchKnowledgeTool((user, query, kb, limit) -> {
            searches.incrementAndGet();
            return List.of();
        }, 5);
        ReactAgent root = new ReactAgent("assistant", "数据助手", new ModelStreamCaller(prompt -> fail("外部调用"), List.of(scripted)),
                bean(AgentHooks.class), bean(ToolExecutor.class), () -> Stream.of(
                        bean(WriteTodosTool.class), bean(DelegateAgentTool.class), bean(AskUserTool.class), knowledge,
                        bean(StartWorkflowTool.class), bean(GitCommitTool.class), bean(GitEditTool.class),
                        bean(com.dataagent.tool.ods.OdsListTablesTool.class), bean(com.dataagent.tool.git.GitDiffTool.class)));
        return new ChatRuntime(Optional.of(root), new WorkflowRunner(bean(PostgresConversationStore.class),
                List.of(KnowledgeAnalystGraph.build(root), bean(DbtModelingWorkflow.class).build(root))));
    }

    private RunExecution planTurn(AccountIdentity owner, String session, String message, QuestionReply reply, List<AgentEvent> events) {
        AccountToolContext account = new AccountToolContext(owner.userId(), "repo", "token", 1L, null);
        return bean(PostgresConversationStore.class).begin(owner, session, new UserMessage(message), reply,
                GitToolContext.forTurn(account, session), events::add);
    }

    private AssistantMessage delegate() {
        return toolCall("d1", "delegate_agent", """
                {"agent":"knowledge-analyst","task":"只查净额"}""");
    }

    @Test void resumesAnalystWithoutOpeningDbt() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        List<AgentEvent> events = new ArrayList<>();
        String input = "仅父对话可见";
        RunExecution first = planTurn(owner, session, input, null, events);
        String id = first.state().runId();
        Queue<AssistantMessage> responses = new ArrayDeque<>(List.of(toolCall("create", "write_todos", """
                {"goal":"查净额","todos":[{"id":"t1","title":"核对","status":"IN_PROGRESS"}]}"""),
                delegate(), toolCall("search","search_knowledge","{\"query\":\"净额\"}"),
                toolCall("q1","ask_user","{\"question\":\"选哪个？\"}"),
                toolCall("q2","ask_user","{\"question\":\"确认吗？\"}"),
                new AssistantMessage("口径依据"), toolCall("finish", "write_todos", """
                {"planId":"plan-%s","todos":[{"id":"t1","title":"核对","status":"COMPLETED","note":"净额"}]}""".formatted(id)),
                new AssistantMessage("汇总")));
        AtomicInteger searches = new AtomicInteger();
        List<String> analyst = new ArrayList<>();
        ChatRuntime runtime = scriptedPlan(responses, analyst, searches);
        runtime.run(first, input, null);
        AgentEvent paused = events.get(events.size() - 1);
        assertEquals("d1", paused.getPendingToolCallId());
        assertEquals("q1", paused.getPendingQuestion().toolCallId());
        WorkflowInstanceStore workflows = bean(WorkflowInstanceStore.class);
        WorkflowSnapshot waiting = workflows.findWaiting(owner.userId(), session).orElseThrow();
        assertEquals(DelegateAgentTool.WORKFLOW, waiting.workflowName());
        for (String question : List.of("q1", "q2")) {
            ExecutionPlan plan = PlanState.current(latestState(owner, session));
            QuestionReply answer = new QuestionReply(question, null, plan.waitingRunId());
            RunExecution next = planTurn(owner, session, "确认", answer, events);
            assertEquals(waiting.nodeVisitId(), next.state().claimedWorkflow().nodeVisitId());
            scriptedPlan(responses, analyst, searches).run(next, "确认", answer);
        }
        assertEquals(4, analyst.size()); // 检索、两次提问、最终结论
        assertTrue(analyst.stream().allMatch(text -> text.contains("只查净额") && !text.contains(input) && !text.contains("write_todos")));
        assertEquals(1, searches.get());
        assertEquals(1L, events.stream().filter(e -> e.getEventType() == AgentEventType.TOOL_COMPLETED
                && "d1".equals(e.getToolCall().getToolCallId())).count());
        assertEquals(PlanStatus.COMPLETED, bean(ChatRunPersistenceService.class).latestPlan(owner.userId(), session, "plan-" + id).status());
        assertTrue(responses.isEmpty());
    }


    @Test void rebindsOnlyAfterCompletion() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        String runId = begin(owner, session, new UserMessage("开始"), null).state().runId();
        WorkflowInstanceStore workflows = bean(WorkflowInstanceStore.class);
        PostgresConversationStore store = bean(PostgresConversationStore.class);
        WorkflowSnapshot first = store.startWorkflow(owner, session, runId, WorkflowSnapshot.start("first", 1, "a", Map.of()));
        store.completeWorkflow(owner, runId, first, first.nextNode(com.dataagent.runtime.workflow.WorkflowGraph.END, Map.of()));
        WorkflowSnapshot second = store.startWorkflow(owner, session, runId, WorkflowSnapshot.start("second", 1, "b", Map.of()));
        assertEquals(second.instanceId(), bean(ChatRunPersistenceService.class).getById(runId).getWorkflowInstanceId());
        assertEquals("COMPLETED", workflows.getById(first.instanceId()).getWorkflowStatus());
        store.completeWorkflow(owner, runId, second, second.nextNode(com.dataagent.runtime.workflow.WorkflowGraph.END, Map.of()));
        bean(ChatRunPersistenceService.class).finish(owner.userId(), runId, ConversationRunStatus.COMPLETED, null);
    }

    @Test void protectsRunningAndWaitingBindings() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        String id = begin(owner, session, new UserMessage("开始"), null).state().runId();
        ChatRunPersistenceService runs = bean(ChatRunPersistenceService.class);
        PostgresConversationStore store = bean(PostgresConversationStore.class);
        WorkflowSnapshot first = store.startWorkflow(owner, session, id, WorkflowSnapshot.start("demo", 1, "a", Map.of()));
        String other = UUID.randomUUID().toString();
        assertFalse(runs.bindWorkflowInstance(owner.userId(), session, id, other));
        store.pauseWorkflow(owner, id, first, first.withDirectQuestion(new PendingQuestion("q", "继续?", List.of())));
        assertFalse(runs.bindWorkflowInstance(owner.userId(), session, id, other));
        assertFalse(runs.bindWorkflowInstance(createUser(), session, id, other));
        assertFalse(runs.bindWorkflowInstance(owner.userId(), "other", id, other));
        store.finishIncomplete(owner, id, ConversationRunStatus.FAILED, "模拟失败", 1, 1, null, null);
    }

    @Test void interruptsOnlyOrphans() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        String valid = UUID.randomUUID().toString();
        PostgresConversationStore store = bean(PostgresConversationStore.class);
        WorkflowInstanceStore workflows = bean(WorkflowInstanceStore.class);
        ExecutionPlan retained = waitForPlan(owner, begin(owner, valid, new UserMessage("保留"), null), true);
        ExecutionPlan original = waitForPlan(owner, begin(owner, session, new UserMessage("开始"), null), true);
        RunExecution second = begin(owner, session, new UserMessage("继续"), new QuestionReply("q", null, original.waitingRunId()));
        WorkflowSnapshot claimed = second.state().claimedWorkflow();
        store.pauseWorkflow(owner, second.state().runId(), claimed,
                claimed.withAnswer(null).withDirectQuestion(new PendingQuestion("q","重复 ID 的新问题", List.of())));
        store.interruptActive();
        assertEquals("INTERRUPTED", workflows.getById(claimed.instanceId()).getWorkflowStatus());
        assertTrue(workflows.findWaiting(owner.userId(), valid).isPresent());
        ChatRunPersistenceService runs = bean(ChatRunPersistenceService.class);
        ExecutionPlan stopped = runs.latestPlan(owner.userId(), session, original.planId());
        assertEquals(PlanStatus.STOPPED, stopped.status());
        store.interruptActive();
        assertEquals(stopped, runs.latestPlan(owner.userId(), session, original.planId()));
        assertEquals(retained, runs.latestPlan(owner.userId(), valid, retained.planId()));
        assertNotNull(begin(owner, valid, new UserMessage("答复"), new QuestionReply("q", null, retained.waitingRunId())).state().claimedWorkflow());
    }


    private ExecutionPlan waitForPlan(AccountIdentity owner, RunExecution execution, boolean workflow) {
        String id = execution.state().runId();
        AgentState state = execution.state().chatState();
        ExecutionPlan plan = state == null ? initialPlan(id) : PlanState.current(state);
        PendingQuestion question = new PendingQuestion("q", "请确认口径", List.of());
        PostgresConversationStore store = bean(PostgresConversationStore.class);
        String instanceId = null;
        if (workflow) {
            WorkflowSnapshot current = execution.state().claimedWorkflow();
            if (current == null) {
                current = store.startWorkflow(owner, execution.state().sessionId(), id,
                        WorkflowSnapshot.start("demo", 1, "review", Map.of()));
            }
            store.pauseWorkflow(owner, id, current, current.withAnswer(null).withDirectQuestion(question));
            instanceId = current.instanceId();
        }
        if (state == null || !workflow) {
            AssistantMessage call = workflow ? toolCall("w", "startWorkFlow", "{\"workflow\":\"demo\",\"request\":\"核对\"}")
                    : toolCall("q", "ask_user", "{}");
            state = new AgentState(List.of(call));
            state.setPendingToolBatch(new PendingToolBatch(question, List.of(), List.of(call.getToolCalls().get(0).name()), id, 1, instanceId));
        }
        ExecutionPlan waiting = PlanRules.pause(plan, id);
        PlanState.put(state, waiting);
        store.finishCompleted(owner, id, 2, 1, state, new AssistantMessage(question.questionText()), waiting);
        return waiting;
    }

    @Test void rejectsStaleRoundWithReusedToolId() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        ExecutionPlan first = waitForPlan(owner, begin(owner, session, new UserMessage("开始"), null), false);
        QuestionReply old = new QuestionReply("q", null, first.waitingRunId());
        RunExecution next = begin(owner, session, new UserMessage("第一轮"), old);
        waitForPlan(owner, next, false);
        assertThrows(StaleQuestionReplyException.class, () -> begin(owner, session, new UserMessage("旧答复"), old));
        assertThrows(StaleQuestionReplyException.class, () -> begin(owner, session, new UserMessage("漏了轮次"), new QuestionReply("q", null)));
    }

    @Test
    void rejectsPlanReplyWhenOrdinaryQuestionReusesTheId() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        List<AgentEvent> events = new ArrayList<>();
        RunExecution first = planTurn(owner, session, "开始", null, events);
        String id = first.state().runId();
        Queue<AssistantMessage> script = new ArrayDeque<>(List.of(
                toolCall("create", "write_todos", """
                        {"goal":"核算","todos":[{"id":"t1","title":"分析","status":"IN_PROGRESS"}]}"""),
                toolCall("q", "ask_user", """
                        {"question":"确认口径？"}"""),
                toolCall("finish", "write_todos", """
                        {"planId":"plan-%s","todos":[{"id":"t1","title":"分析","status":"COMPLETED","note":"已确认"}]}"""
                        .formatted(id)),
                new AssistantMessage("完成"),
                toolCall("q", "ask_user", """
                        {"question":"新的问题？"}""")));
        ChatRuntime runtime = scriptedPlan(script, new ArrayList<>(), new AtomicInteger());
        runtime.run(first, "开始", null);
        QuestionReply old = new QuestionReply("q", null, id);
        runtime.run(planTurn(owner, session, "确认", old, events), "确认", old);
        runtime.run(planTurn(owner, session, "其他问题", null, events), "其他问题", null);
        AgentState ordinary = latestState(owner, session);
        assertNull(PlanState.current(ordinary));
        assertEquals("q", ordinary.pendingQuestion().toolCallId());
        assertThrows(StaleQuestionReplyException.class, () -> begin(owner, session, new UserMessage("旧答复"), old));
        assertNotNull(begin(owner, session, new UserMessage("新答复"), new QuestionReply("q", null)));
    }

    @Test void oneClaimWins() throws Exception {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        ExecutionPlan first = waitForPlan(owner, begin(owner, session, new UserMessage("开始"), null), false);
        AtomicInteger accepted = new AtomicInteger();
        java.util.concurrent.CyclicBarrier gate = new java.util.concurrent.CyclicBarrier(2);
        java.util.concurrent.Callable<Boolean> claim = () -> {
            gate.await(10, java.util.concurrent.TimeUnit.SECONDS);
            try {
                begin(owner, session, new UserMessage("选择"), new QuestionReply("q", null, first.waitingRunId()));
                accepted.incrementAndGet();
                return true;
            } catch (com.dataagent.model.exception.ActiveConversationRunException rejected) {
                return false;
            }
        };
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            for (java.util.concurrent.Future<Boolean> result : pool.invokeAll(List.of(claim, claim))) result.get();
            assertEquals(1, accepted.get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test void failedAnswerDoesNotReactivateOldPlan() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        ExecutionPlan first = waitForPlan(owner, begin(owner, session, new UserMessage("开始"), null), false);
        RunExecution claimed = begin(owner, session, new UserMessage("答复"), new QuestionReply("q", null, first.waitingRunId()));
        bean(PostgresConversationStore.class).finishIncomplete(owner, claimed.state().runId(), ConversationRunStatus.FAILED,
                "失败", 1, 1, null, PlanRules.stop(PlanState.current(claimed.state().chatState())));
        RunExecution next = begin(owner, session, new UserMessage("新问题"), null);
        assertNull(PlanState.current(next.state().chatState()));
    }

    @Test void carriesDecisionsAcrossTwoPauses() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        ExecutionPlan first = waitForPlan(owner, begin(owner, session, new UserMessage("开始"), null), true);
        RunExecution next = begin(owner, session, new UserMessage("最后不用列验证项"), new QuestionReply("q", null, first.waitingRunId()));
        ExecutionPlan second = waitForPlan(owner, next, true);
        RunExecution last = begin(owner, session, new UserMessage("确认"), new QuestionReply("q", null, second.waitingRunId()));
        List<PlanFeedback> feedback = PlanState.feedback(last.state().chatState());
        assertEquals(List.of("最后不用列验证项", "确认"), feedback.stream().map(PlanFeedback::answer).toList());
        assertFalse(bean(ChatRunPersistenceService.class).getById(last.state().runId())
                .getExecutionPlanJson().contains("最后不用列验证项"));
    }

    @Test void restoresWaitAndAdvancesVersion() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        ExecutionPlan first = waitForPlan(owner, begin(owner, session, new UserMessage("开始"), null), true);
        QuestionReply reply = new QuestionReply("q", null, first.waitingRunId());
        RunExecution next = begin(owner, session, new UserMessage("答复"), reply);
        ExecutionPlan returned = PlanRules.pause(PlanState.current(next.state().chatState()), first.waitingRunId());
        bean(PostgresConversationStore.class).rejectWorkflowResume(owner, next.state().runId(),
                next.state().claimedWorkflow(), "范围变更", returned);
        assertEquals(first.waitingRunId(), returned.waitingRunId());
        RunExecution retried = begin(owner, session, new UserMessage("重试"), reply);
        assertEquals(5, PlanState.current(retried.state().chatState()).version());
        assertEquals(1, PlanState.feedback(retried.state().chatState()).size());
    }


    @Test void doesNotPublishRolledBackPlan() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        String id = begin(owner, session, new UserMessage("核算"), null).state().runId();
        PostgresConversationStore store = bean(PostgresConversationStore.class);
        AssistantMessage call = toolCall("write", "write_todos", "{}");
        store.appendAssistant(owner, id, 1, 1, call);
        ToolResultPart receipt = ConversationTranscript.toolResult(call.getToolCalls().get(0), "ok");
        jdbc.execute("alter table chat_run add constraint reject_progress check (execution_plan_json is null) not valid");
        try {
            assertThrows(org.springframework.dao.DataIntegrityViolationException.class,
                    () -> store.appendToolResult(owner, id, 2, 1, 1, receipt, 0, initialPlan(id)));
        } finally {
            jdbc.execute("alter table chat_run drop constraint reject_progress");
        }
        assertTrue(bean(HistoryMessagePersistenceService.class).messagesByRun(owner.userId(), session)
                .get(id).stream().noneMatch(ToolResponseMessage.class::isInstance));
        bean(ChatRunPersistenceService.class).finish(owner.userId(), id, ConversationRunStatus.FAILED, "模拟写失败");
    }


    private ExecutionPlan initialPlan(String id) {
        return PlanRules.update(null, new WriteTodosArguments(null, "核算",
                List.of(new PlanTodo("t1", "分析", TodoStatus.IN_PROGRESS, null))), id);
    }

    @Test void roundTripsPlanAndFeedback() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        String id = begin(owner, session, new UserMessage("核算"), null).state().runId();
        AgentState state = new AgentState(List.of(new UserMessage("核算")));
        ExecutionPlan plan = initialPlan(id);
        PlanFeedback item = new PlanFeedback("修改吗", "revise", "取消验证");
        PlanState.put(state, plan);
        PlanState.remember(state, item);
        bean(ChatCheckpointPersistenceService.class).put(owner.userId(), session, id, state);
        bean(ChatRunPersistenceService.class).finish(owner.userId(), id, ConversationRunStatus.COMPLETED, null);
        AgentState restored = latestState(owner, session);
        assertEquals(plan, PlanState.current(restored));
        assertEquals(List.of(item), PlanState.feedback(restored));
        assertNull(PlanState.current(new AgentState(List.of())));
    }

    @Test void storesProgressOnlyForOwner() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        String id = begin(owner, session, new UserMessage("核算"), null).state().runId();
        ExecutionPlan plan = initialPlan(id);
        ChatRunPersistenceService runs = bean(ChatRunPersistenceService.class);
        runs.savePlan(owner.userId(), session, id, plan);
        assertEquals(plan, runs.latestPlan(owner.userId(), session, plan.planId()));
        assertNull(runs.latestPlan(createUser(), session, plan.planId()));
        assertFalse(runs.getById(id).getExecutionPlanJson().contains("executionPlanFeedback"));
        runs.finish(owner.userId(), id, ConversationRunStatus.COMPLETED, null);
    }

    private static ConfigurableApplicationContext context;
    private static String jdbcUrl, dbUser, dbPassword, schema;
    private static JdbcTemplate jdbc;

    @BeforeAll static void startIsolatedSchema() throws Exception {
        jdbcUrl = requiredEnvironment("NAMING_TEST_JDBC_URL");
        dbUser = requiredEnvironment("NAMING_TEST_DB_USER");
        dbPassword = requiredEnvironment("NAMING_TEST_DB_PASSWORD");
        schema = "naming_test_" + UUID.randomUUID().toString().replace("-", "");
        try (Connection connection = DriverManager.getConnection(jdbcUrl, dbUser, dbPassword);
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE SCHEMA " + schema);
        }
        int odsPort = 9030;
        String odsHost = "unconfigured";
        if (Boolean.getBoolean("ods.starrocks.tests")) {
            odsWarehouse = new StarRocksFixture();
            odsWarehouse.start();
            odsWarehouse.seedOrderModel();
            odsPort = odsWarehouse.reader(false).port();
            odsHost = odsWarehouse.reader(false).host();
        }
        byte[] testKey = new byte[32];
        new java.security.SecureRandom().nextBytes(testKey);
        String passwordHash = new BCryptPasswordEncoder(4).encode("naming-test-only");
        context = SpringApplication.run(AgentApplication.class,
                "--spring.config.location=classpath:/naming-test.properties",
                "--app.account.token-encryption-key=" + java.util.Base64.getEncoder().encodeToString(testKey),
                "--app.ods.endpoints[0].host=warehouse", "--app.ods.endpoints[0].port=9030",
                "--app.ods.endpoints[1].host=other", "--app.ods.endpoints[1].port=9030",
                "--app.ods.endpoints[2].host=warehouse", "--app.ods.endpoints[2].port=9031",
                "--app.ods.endpoints[3].host=" + odsHost, "--app.ods.endpoints[3].port=" + odsPort,
                "--app.ods.endpoints[3].allow-plaintext=true",
                "--spring.datasource.url=" + jdbcUrl,
                "--spring.datasource.username=" + dbUser,
                "--spring.datasource.password=" + dbPassword,
                "--spring.datasource.hikari.schema=" + schema,
                "--spring.flyway.schemas=" + schema,
                "--spring.flyway.default-schema=" + schema,
                "--spring.flyway.placeholders.bootstrapAdminPasswordHash=" + passwordHash);
        jdbc = new JdbcTemplate(context.getBean(DataSource.class));
    }

    @AfterAll static void closeIsolatedSchema() throws Exception {
        if (context != null) context.close();
        if (odsWarehouse != null) odsWarehouse.close();
        if (schema != null) {
            try (Connection connection = DriverManager.getConnection(jdbcUrl, dbUser, dbPassword);
                 Statement statement = connection.createStatement()) {
                statement.execute("DROP SCHEMA " + schema + " CASCADE");
            }
        }
    }

    @Test void oldColumnsAndSoftDeleteRemainUsable() {
        UUID userId = createUser();
        String sessionId = UUID.randomUUID().toString();
        String runId = UUID.randomUUID().toString();
        bean(ChatSessionPersistenceService.class).createIfAbsent(userId, sessionId, "test");
        bean(ChatRunPersistenceService.class).create(userId, runId, sessionId);
        PendingQuestion question = new PendingQuestion("call-2", "选哪个分支？", List.of("main", "dev"));
        AssistantMessage message = AssistantMessage.builder().toolCalls(List.of(
                new AssistantMessage.ToolCall("call-2", "function", "ask_user", "{}"))).build();
        PendingToolBatch pending = new PendingToolBatch(question, List.of(), null, "run-origin", 3);
        AgentState state = new AgentState(List.of(message), Map.of("node", "plan"));
        state.setPendingToolBatch(pending);
        bean(ChatCheckpointPersistenceService.class).put(userId, sessionId, runId, state);

        WorkflowSnapshot snapshot = WorkflowSnapshot.start("test-workflow", 1, "plan", Map.of("spec", "model"));
        WorkflowSnapshot binding = bean(WorkflowInstanceStore.class).start(new AccountIdentity(userId), sessionId, runId, snapshot);
        WorkflowInstanceEntity workflow = bean(WorkflowInstanceStore.class).getById(binding.instanceId());
        assertEquals("test-workflow", workflow.getWorkflowName());
        assertEquals("RUNNING", workflow.getWorkflowStatus());
        assertTrue(workflow.getWorkflowSnapshotJson().contains("plan"));

        bean(HistoryMessagePersistenceService.class).append(userId, sessionId, runId, new UserMessage("hello"));
        assertEquals("hello", bean(HistoryMessagePersistenceService.class).messagesByRun(userId, sessionId).get(runId).get(0).getText());

        assertTrue(bean(ChatRunPersistenceService.class).finish(userId, runId, ConversationRunStatus.COMPLETED, null));
        AgentState restored = latestState(new AccountIdentity(userId), sessionId);
        assertEquals(3, restored.getPendingToolBatch().originAssistantMessageSequence());
        assertEquals("plan", restored.getBusinessData().get("node"));
        assertTrue(jdbc.queryForObject("SELECT pending_question::text FROM chat_checkpoint WHERE run_id=?", String.class, runId)
                .contains("originAssistantSequence"));

        GitChangeSet draft = new GitChangeSet();
        draft.setChangeSetId(UUID.randomUUID().toString());
        draft.setSessionId(sessionId);
        draft.setRepositoryName("owner/repo");
        draft.setBranchName("main");
        draft.setBaseCommitSha("base-commit");
        draft.getFileChangesByPath().put("model.sql", new GitFileChange(null, null, "select 1"));
        bean(GitChangeSetRepository.class).save(userId, draft);
        assertEquals("select 1", bean(GitChangeSetRepository.class).find(userId, sessionId).orElseThrow()
                .getFileChangesByPath().get("model.sql").currentContent());
        assertEquals("owner/repo", jdbc.queryForObject("SELECT repository FROM git_change_set WHERE session_id=?", String.class, sessionId));

        bean(ChatSessionPersistenceService.class).removeById(sessionId);
        assertNull(bean(ChatSessionPersistenceService.class).getById(sessionId));
        assertDeleted("chat_session", "session_id", sessionId);
        UUID deletedUser = createUser();
        bean(UserAccountPersistenceService.class).removeById(deletedUser);
        assertNull(bean(UserAccountPersistenceService.class).getById(deletedUser));
        assertDeleted("user_account", "user_id", deletedUser);
        UUID configuredUser = createUser();
        UserRepositoryConfigEntity configuration = new UserRepositoryConfigEntity();
        configuration.setUserId(configuredUser);
        configuration.setMetricStoreRepository("owner/repo");
        bean(UserRepositoryConfigPersistenceService.class).save(configuration);
        bean(UserRepositoryConfigPersistenceService.class).removeById(configuredUser);
        assertNull(bean(UserRepositoryConfigPersistenceService.class).getById(configuredUser));
        assertDeleted("user_repository_config", "user_id", configuredUser);
    }

    @Test void chatReplyPreservesCompletedReceiptsWhenClosingClaimedQuestion() {
        UUID userId = createUser();
        AccountIdentity identity = new AccountIdentity(userId);
        String sessionId = UUID.randomUUID().toString();
        PostgresConversationStore conversationStore = bean(PostgresConversationStore.class);
        RunExecution firstRunExecution = begin(identity, sessionId, new UserMessage("start"), null);
        AssistantMessage batch = AssistantMessage.builder().toolCalls(List.of(
                new AssistantMessage.ToolCall("search", "function", "search", "{}"),
                new AssistantMessage.ToolCall("ask", "function", "ask_user", "{}"),
                new AssistantMessage.ToolCall("tail", "function", "search", "{}"))).build();
        ToolResultPart completedError = new ToolResultPart("search", "search", List.of(TextPart.of("original error")), true, null, Map.of());
        PendingQuestion question = new PendingQuestion("ask", "Continue?", List.of());
        PendingToolBatch pending = new PendingToolBatch(question, List.of(completedError), List.of("search", "ask_user"), firstRunExecution.state().runId(), 1);
        AgentState state = new AgentState(List.of(batch, new SystemMessage("hook note")));
        state.setPendingToolBatch(pending);
        conversationStore.finishCompleted(identity, firstRunExecution.state().runId(), 1, 1, state, batch, null);

        RunExecution claimedRunExecution = begin(identity, sessionId, new UserMessage("yes"), new QuestionReply("ask", null));
        assertEquals("search", claimedRunExecution.state().chatState().getPendingToolBatch().completedReceipts().get(0).id());
        AgentState closed = latestState(new AccountIdentity(userId), sessionId);
        assertNull(closed.getPendingToolBatch());
        assertEquals("hook note", closed.messages().get(2).getText());
        ToolResponseMessage receipts = (ToolResponseMessage) closed.messages().get(1);
        assertEquals(List.of("search", "ask", "tail"), receipts.getResults().stream().map(ToolResultPart::id).toList());
        assertTrue(receipts.getResults().get(0).isError());
        assertEquals("original error", receipts.getResults().get(0).toToolResponse().responseData());
        assertEquals("yes", receipts.getResults().get(1).toToolResponse().responseData());
        assertEquals("执行结果未确认，不自动重试", receipts.getResults().get(2).toToolResponse().responseData());
    }

    @Test void staleWorkflowCannotOverwriteAdvancedNode() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        PostgresConversationStore store = bean(PostgresConversationStore.class);
        String runId = begin(owner, session, new UserMessage("开始"), null).state().runId();
        WorkflowSnapshot initial = WorkflowSnapshot.start("test-workflow", 1, "plan", Map.of());
        WorkflowSnapshot current = store.startWorkflow(owner, session, runId, initial);

        assertEquals(0L, current.instanceVersion());
        WorkflowSnapshot saved = store.advanceWorkflow(owner, runId, current, current.nextNode("review", Map.of()));
        assertEquals(1L, saved.instanceVersion());
        assertThrows(IllegalStateException.class,
                () -> store.advanceWorkflow(owner, runId, current, current.nextNode("draft", Map.of())));

        WorkflowInstanceEntity row = bean(WorkflowInstanceStore.class).getById(current.instanceId());
        assertEquals(1L, row.getInstanceVersion().longValue());
        assertEquals("review", JSON.parseObject(row.getWorkflowSnapshotJson()).getString("node"));
    }

    @Test void pausedWorkflowToolResumesAcrossTwoClaimsAndCompletedWorkflowSurvivesMainFailure() {
        UUID userId = createUser();
        AccountIdentity identity = new AccountIdentity(userId);
        String sessionId = UUID.randomUUID().toString();
        PostgresConversationStore conversationStore = bean(PostgresConversationStore.class);
        RunExecution firstRunExecution = begin(identity, sessionId, new UserMessage("start"), null);
        WorkflowSnapshot initial = WorkflowSnapshot.start("test-workflow", 1, "plan", Map.of());
        WorkflowSnapshot binding = conversationStore.startWorkflow(identity, sessionId, firstRunExecution.state().runId(), initial);
        PendingQuestion firstQuestion = new PendingQuestion("first", "First?", List.of());
        WorkflowSnapshot firstWaiting = binding.withDirectQuestion(firstQuestion);
        conversationStore.pauseWorkflow(identity, firstRunExecution.state().runId(), binding, firstWaiting);

        AssistantMessage parentBatch = AssistantMessage.builder().toolCalls(List.of(
                new AssistantMessage.ToolCall("call-wf", "function", "startWorkFlow", "{\"workflow\":\"test-workflow\",\"request\":\"start\"}"))).build();
        AgentState firstChat = new AgentState(List.of(new UserMessage("start"), parentBatch));
        firstChat.setPendingToolBatch(new PendingToolBatch(firstQuestion, List.of(), List.of("startWorkFlow"),
                firstRunExecution.state().runId(), 1, binding.instanceId()));
        conversationStore.finishCompleted(identity, firstRunExecution.state().runId(), 2, 1, firstChat, new AssistantMessage("First?"), null);

        ConversationHistoryView snap = conversationStore.getConversationHistoryView(identity, sessionId).orElseThrow();
        assertEquals(firstQuestion, snap.getPendingQuestion());
        assertEquals("call-wf", snap.getPendingToolCallId());
        assertEquals(firstRunExecution.state().runId(), snap.getPendingToolOriginRunId());

        RunExecution secondRunExecution = begin(identity, sessionId, new UserMessage("one"), new QuestionReply("first", null));
        assertFalse(secondRunExecution.state().inWorkflow());
        WorkflowSnapshot second = secondRunExecution.state().requireClaimedWorkflow(binding.instanceId());
        assertEquals(2L, second.instanceVersion());
        PendingQuestion secondQuestion = new PendingQuestion("second", "Second?", List.of());
        WorkflowSnapshot secondWaiting = second.withDirectQuestion(secondQuestion).withAnswer(null);
        conversationStore.pauseWorkflow(identity, secondRunExecution.state().runId(), second, secondWaiting);
        AgentState secondChat = secondRunExecution.state().chatState();
        secondChat.setPendingToolBatch(secondChat.getPendingToolBatch().withWorkflowQuestion(secondQuestion));
        conversationStore.finishCompleted(identity, secondRunExecution.state().runId(), 2, 1, secondChat, new AssistantMessage("Second?"), null);

        RunExecution thirdRunExecution = begin(identity, sessionId, new UserMessage("two"), new QuestionReply("second", null));
        WorkflowSnapshot third = thirdRunExecution.state().requireClaimedWorkflow(binding.instanceId());
        assertEquals(4L, third.instanceVersion());
        conversationStore.completeWorkflow(identity, thirdRunExecution.state().runId(), third, third.nextNode(com.dataagent.runtime.workflow.WorkflowGraph.END, Map.of("result", "ok")));
        conversationStore.finishIncomplete(identity, thirdRunExecution.state().runId(), ConversationRunStatus.FAILED, "summary failed", 2, 1, null, null);

        WorkflowInstanceEntity completedRow = bean(WorkflowInstanceStore.class).getById(binding.instanceId());
        assertEquals("COMPLETED", completedRow.getWorkflowStatus());
    }

    @Test void renamedServicesWireWithoutDuplicateBeans() {
        assertEquals(1, context.getBeansOfType(ConversationStore.class).size());
        assertEquals(1, context.getBeansOfType(GitChangeSetRepository.class).size());
        assertNotNull(bean(com.dataagent.tool.git.GitChangeSetService.class));
        assertSame(bean(GitChangeSetPersistenceService.class), context.getBean("gitChangeSetPersistenceService"));
    }

    @Test void memorySearchIsOwnedAndDistinct() {
        UUID a = createUser();
        UUID b = createUser();
        UserMemoryService memory = bean(UserMemoryService.class);
        MemoryItem x = new MemoryItem(new UUID(0, 1), "单位是万元", List.of("金额", "展示偏好"));
        MemoryItem y = new MemoryItem(new UUID(0, 2), "使用折线图", List.of("展示偏好"));
        MemoryItem other = new MemoryItem(UUID.randomUUID(), "私有", List.of("金额", "仅 B"));
        memory.insert(b, other);
        memory.insert(a, y);
        memory.insert(a, x);
        assertEquals(List.of(x, y), memory.search(a, x.tags()));
        assertTrue(memory.find(b, x.id()).isEmpty());
        assertTrue(memory.search(a, List.of("未知")).isEmpty());
        assertEquals(2, memory.listTags(a).size());
        assertFalse(memory.listTags(a).contains("仅 B"));
        assertEquals(List.of(other), memory.search(b, List.of("金额")));
        jdbc.update("UPDATE user_memory SET content=content WHERE user_id=?", a);
        assertEquals(List.of(x, y), memory.search(a, List.of("展示偏好")));
    }

    @Test void memoryChangesRequireOriginalVersion() {
        UUID a = createUser();
        UUID b = createUser();
        UserMemoryService memory = bean(UserMemoryService.class);
        MemoryItem x = new MemoryItem(UUID.randomUUID(), "万元", List.of("金额"));
        MemoryItem y = new MemoryItem(UUID.randomUUID(), "折线图", List.of("图表"));
        MemoryItem edited = new MemoryItem(x.id(), x.content(), List.of("单位"));
        memory.insert(a, x);
        memory.insert(a, y);
        memory.insert(b, new MemoryItem(UUID.randomUUID(), "亿元", x.tags()));
        assertFalse(memory.softDelete(b, x.id(), 1));
        assertFalse(memory.replace(b, edited, 1));
        assertTrue(memory.replace(a, edited, 1));
        assertFalse(memory.listTags(a).contains("金额"));
        assertTrue(memory.replace(a, x, 2));
        assertEquals(3L, memory.find(a, x.id()).orElseThrow().version());
        assertFalse(memory.replace(a, edited, 1));
        assertFalse(memory.softDelete(a, x.id(), 1));
        assertTrue(memory.softDelete(a, x.id(), 3));
        assertTrue(memory.find(a, x.id()).isEmpty());
        assertFalse(memory.replace(a, edited, 3));
        assertFalse(memory.listTags(a).contains("金额"));
        bean(UserAccountPersistenceService.class).removeById(a);
        assertDeleted("user_memory", "id", y.id());
        assertEquals(x.tags(), memory.listTags(b));
    }

    @Test void memoryToolsWriteDirectlyForTheBoundUser() {
        UUID owner = createUser();
        UUID other = createUser();
        UserMemoryService memory = bean(UserMemoryService.class);
        ToolContext invocation = new ToolContext(Map.of());
        MemoryUpsertTool upsert = bean(MemoryUpsertTool.class);
        MemoryDeleteTool delete = bean(MemoryDeleteTool.class);
        upsert.bind(owner);
        delete.bind(owner);
        MemoryWriteResponse created = upsert.execute(new MemoryUpsertArguments(null, "万元", List.of("金额")), invocation);
        assertEquals("created", created.status());
        UUID id = created.id();
        MemorySnapshot original = new MemorySnapshot(new MemoryItem(id, "万元", List.of("金额")), 1);
        assertEquals(original, memory.find(owner, id).orElseThrow());

        MemoryUpsertArguments edit = new MemoryUpsertArguments(id, "亿元", List.of("单位"));
        MemoryDeleteArguments removal = new MemoryDeleteArguments(id);
        MemoryUpsertTool otherUpsert = bean(MemoryUpsertTool.class);
        MemoryDeleteTool otherDelete = bean(MemoryDeleteTool.class);
        otherUpsert.bind(other);
        otherDelete.bind(other);
        assertEquals("记忆不存在", assertThrows(IllegalArgumentException.class,
                () -> otherUpsert.execute(edit, invocation)).getMessage());
        assertEquals("记忆不存在", assertThrows(IllegalArgumentException.class,
                () -> otherDelete.execute(removal, invocation)).getMessage());
        assertEquals(original, memory.find(owner, id).orElseThrow());
        assertTrue(memory.listTags(other).isEmpty());

        assertEquals(new MemoryWriteResponse("updated", id), upsert.execute(edit, invocation));
        assertEquals(new MemorySnapshot(new MemoryItem(id, "亿元", List.of("单位")), 2), memory.find(owner, id).orElseThrow());
        assertEquals(new MemoryWriteResponse("deleted", id), delete.execute(removal, invocation));
        assertTrue(memory.find(owner, id).isEmpty());
        assertDeleted("user_memory", "id", id);
    }

    private MemoryWriteResponse response(ToolResultPart receipt) {
        return JsonMapper.builder().build().readValue(receipt.toToolResponse().responseData(), MemoryWriteResponse.class);
    }

    private AssistantMessage askToSaveMemory(String callId) {
        return AssistantMessage.builder().toolCalls(List.of(new AssistantMessage.ToolCall(
                callId, "function", "ask_user", """
                {"question":"将金额单位保存为万元？","options":["确认新增","取消"]}
                """))).build();
    }

    @Test void modelAsksSeparatelyAndNewTagsAreVisibleOnNextCallAndAcrossSessions() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        PostgresConversationStore store = bean(PostgresConversationStore.class);
        UserMemoryService memory = bean(UserMemoryService.class);
        JsonMapper json = JsonMapper.builder().build();
        List<List<String>> catalogs = new ArrayList<>();
        AssistantMessage create = AssistantMessage.builder().toolCalls(List.of(new AssistantMessage.ToolCall(
                "m", "function", "memory_upsert", "{\"content\":\"万元\",\"tags\":[\"金额\"]}"))).build();
        AssistantMessage search = AssistantMessage.builder().toolCalls(List.of(new AssistantMessage.ToolCall(
                "s", "function", "memory_search", "{\"tags\":[\"金额\"]}"))).build();
        Queue<AssistantMessage> script = new ArrayDeque<>(List.of(askToSaveMemory("ask1"), new AssistantMessage("已取消"),
                askToSaveMemory("ask2"), create, new AssistantMessage("已保存"), search, new AssistantMessage("万元")));
        ModelInterceptor capture = (identity, state, tools, attributes, prompt, next) -> {
            ToolCallingChatOptions options = (ToolCallingChatOptions) prompt.getOptions();
            String schema = options.getToolCallbacks().stream().map(tool -> tool.getToolDefinition())
                    .filter(tool -> "memory_search".equals(tool.name())).findFirst().orElseThrow().inputSchema();
            JsonNode tags = json.readTree(schema).at("/properties/tags/items/enum");
            catalogs.add(tags.isMissingNode() ? List.of() : List.of(json.treeToValue(tags, String[].class)));
            assertFalse(schema.contains("万元"));
            return Flux.just(new ChatResponse(List.of(new Generation(script.remove()))));
        };
        ChatRuntime runtime = memoryRuntime(store, capture);
        runMemoryChat(runtime, owner, session, "记住我的金额单位", null);
        assertEquals("ask1", latestState(owner, session).pendingQuestion().toolCallId());
        assertTrue(memory.listTags(owner.userId()).isEmpty());
        QuestionReply firstReply = new QuestionReply("ask1", null);
        runMemoryChat(runtime, owner, session, "取消", firstReply);
        assertNull(latestState(owner, session).pendingQuestion());
        assertTrue(memory.listTags(owner.userId()).isEmpty());

        runMemoryChat(runtime, owner, session, "重新申请", null);
        PendingToolBatch second = latestState(owner, session).getPendingToolBatch();
        assertEquals("ask2", second.pendingQuestion().toolCallId());
        assertTrue(memory.listTags(owner.userId()).isEmpty());
        assertThrows(StaleQuestionReplyException.class, () -> begin(owner, session, new UserMessage("确认新增"), firstReply));
        runMemoryChat(runtime, owner, session, "确认新增", new QuestionReply("ask2", null));
        AgentState saved = latestState(owner, session);
        assertNull(saved.pendingQuestion());
        List<ToolResultPart> results = saved.messages().stream().filter(ToolResponseMessage.class::isInstance)
                .map(ToolResponseMessage.class::cast).flatMap(message -> message.getResults().stream())
                .toList();
        assertEquals(List.of("ask_user", "ask_user", "memory_upsert"), results.stream().map(ToolResultPart::name).toList());
        assertEquals("取消", results.get(0).toToolResponse().responseData());
        assertEquals("确认新增", results.get(1).toToolResponse().responseData());
        MemoryWriteResponse created = response(results.get(2));
        assertEquals("created", created.status());
        assertEquals(List.of(List.of(), List.of(), List.of(), List.of(), List.of("金额")), catalogs);

        catalogs.clear();
        String other = UUID.randomUUID().toString();
        runMemoryChat(runtime, owner, other, "金额单位", null);
        assertEquals(List.of(List.of("金额"), List.of("金额")), catalogs);
        ToolResponseMessage receipt = latestState(owner, other).messages().stream()
                .filter(ToolResponseMessage.class::isInstance).map(ToolResponseMessage.class::cast).findFirst().orElseThrow();
        String text = receipt.getResults().get(0).toToolResponse().responseData();
        List<MemoryItem> hits = json.readValue(text, MemorySearchResponse.class).items();
        assertEquals(1, hits.size());
        assertEquals(created.id(), hits.get(0).id());
        assertEquals("万元", hits.get(0).content());
        assertTrue(script.isEmpty());
    }

    @Test void streamRunsOnlyAfterSuccessfulAdmission() {
        AccountService accounts = bean(AccountService.class);
        AccountIdentity owner = new AccountIdentity(accounts.register("test-" + UUID.randomUUID(), "local-test").userId());
        String session = UUID.randomUUID().toString();
        String other = UUID.randomUUID().toString();
        PostgresConversationStore store = bean(PostgresConversationStore.class);
        ChatRunPersistenceService runs = bean(ChatRunPersistenceService.class);
        AtomicInteger calls = new AtomicInteger();
        ChatRuntime runtime = memoryRuntime(store, (identity, state, tools, attributes, prompt, next) -> {
            assertTrue(runs.hasActive(owner.userId(), session));
            calls.incrementAndGet();
            return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("完成")))));
        });
        ChatService service = new ChatService(bean(ChatProperties.class), store, accounts, runtime, bean(TransactionTemplate.class));

        List<AgentEvent> events = service.stream(owner, new ChatRequest(session, "开始"))
                .collectList().block(Duration.ofSeconds(10));
        assertEquals(AgentEventType.STARTED, events.get(0).getEventType());
        assertEquals(AgentEventType.COMPLETED, events.get(events.size() - 1).getEventType());
        assertFalse(runs.hasActive(owner.userId(), session));
        assertThrows(StaleQuestionReplyException.class, () ->
                service.stream(owner, new ChatRequest(other, "继续", new QuestionReply("old", null))));
        assertTrue(store.getConversationHistoryView(owner, other).isEmpty());
        assertEquals(1, calls.get());
    }

    private AssistantMessage toolCall(String id, String name, String arguments) {
        return AssistantMessage.builder().toolCalls(List.of(new AssistantMessage.ToolCall(id, "function", name, arguments))).build();
    }

    private WorkflowSnapshot runDbt(ChatRuntime runtime, AccountIdentity owner, String session, String input,
            QuestionReply reply, AtomicInteger edits) {
        PostgresConversationStore store = bean(PostgresConversationStore.class);
        AccountToolContext account = new AccountToolContext(owner.userId(), "repo", "token", 1L, null);
        RunExecution runExecution = store.begin(owner, session, new UserMessage(input), reply,
                Map.of(AccountToolContext.TOOL_CONTEXT_KEY, account, AgentTool.SESSION_ID, session), event -> {
                    if (event.getEventType() == AgentEventType.TOOL_STARTED
                            && "git_edit".equals(event.getToolCall().getToolName())) {
                        edits.incrementAndGet();
                    }
                });
        WorkflowSnapshot claimed = runExecution.state().claimedWorkflow();
        runtime.run(runExecution, input, reply);
        return claimed;
    }

    @Test void draftPausesOnConflictingKnowledgeAndKeepsDecisionAcrossRevisions() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        WorkflowInstanceStore workflows = bean(WorkflowInstanceStore.class);
        AtomicInteger edits = new AtomicInteger();
        List<Set<String>> toolNames = new ArrayList<>();
        List<String> instructions = new ArrayList<>();
        List<String> receipts = new ArrayList<>();
        AssistantMessage start = toolCall("start", StartWorkflowTool.NAME,
                "{\"workflow\":\"dbt-modeling\",\"request\":\"新增 GMV\"}");
        String decision = "用户已选财务库《财务指标规范》扣除退款";
        Queue<AssistantMessage> script = new ArrayDeque<>(List.of(start, new AssistantMessage("新增 GMV"),
                new AssistantMessage("财务库《财务指标规范》扣除退款"),
                toolCall("search", SearchKnowledgeTool.NAME, "{\"query\":\"GMV\"}"),
                toolCall("metric", AskUserTool.NAME,
                        "{\"question\":\"财务库《财务指标规范》扣除退款，运营库《运营指标规范》包含退款，本次采用哪种？\"}"),
                new AssistantMessage(decision), new AssistantMessage("已返工。" + decision),
                new AssistantMessage("改为包含退款"), new AssistantMessage("按新需求包含退款"),
                new AssistantMessage("使用运营口径包含退款"), start, new AssistantMessage("独立会话需求"),
                new AssistantMessage("独立计划"), new AssistantMessage("独立草稿")));
        ModelInterceptor capture = (identity, state, tools, attributes, prompt, next) -> {
            toolNames.add(Set.copyOf(tools.keySet()));
            instructions.add(prompt.getInstructions().get(1).getText());
            for (Message message : prompt.getInstructions()) {
                if (message instanceof ToolResponseMessage response) {
                    for (ToolResultPart result : response.getResults()) {
                        receipts.add(result.toToolResponse().responseData());
                    }
                }
            }
            return Flux.just(new ChatResponse(List.of(new Generation(script.remove()))));
        };
        SearchKnowledgeTool search = new SearchKnowledgeTool((userId, query, kb, limit) -> List.of(
                new KnowledgeSearchHit("ops", UUID.randomUUID(), "运营库", UUID.randomUUID(), "运营指标规范",
                        "交易额", "GMV 包含退款", 1, List.of())), 5);
        ReactAgent agent = new ReactAgent("chat", "规则",
                new ModelStreamCaller(prompt -> fail("不能请求外部服务"), List.of(capture)),
                bean(AgentHooks.class), bean(ToolExecutor.class), () -> Stream.of(
                        new StartWorkflowTool(Map.of(DbtModelingWorkflow.NAME, "建模")), search, bean(AskUserTool.class),
                        bean(GitEditTool.class), bean(GitCommitTool.class), bean(GitDiscardTool.class),
                        bean(MemoryUpsertTool.class), bean(MemoryDeleteTool.class)));
        ChatRuntime runtime = new ChatRuntime(Optional.of(agent), new WorkflowRunner(bean(PostgresConversationStore.class),
                List.of(bean(DbtModelingWorkflow.class).build(agent))));

        runDbt(runtime, owner, session, "新增 GMV", null, edits);
        WorkflowSnapshot waiting = workflows.waiting(owner.userId(), session).orElseThrow();
        assertEquals("draft", waiting.nodeId());
        assertEquals("developer", waiting.activeAgentName());
        assertEquals("metric", waiting.pendingQuestion().toolCallId());
        assertEquals(0, edits.get());
        assertEquals(5, instructions.size());
        assertTrue(instructions.get(3).contains("财务指标规范"));
        assertTrue(receipts.stream().anyMatch(result -> result.contains("运营指标规范")));
        assertTrue(toolNames.get(3).containsAll(Set.of("ask_user", "search_knowledge", "git_edit")));
        for (String tool : List.of("git_commit", "git_discard", "memory_upsert", "memory_delete")) {
            assertFalse(toolNames.get(3).contains(tool), tool);
        }

        WorkflowSnapshot claimed = runDbt(runtime, owner, session, "扣除退款", new QuestionReply("metric", null), edits);
        assertEquals(waiting.nodeVisitId(), claimed.nodeVisitId());
        assertTrue(receipts.contains("扣除退款"));
        WorkflowSnapshot review = workflows.waiting(owner.userId(), session).orElseThrow();
        assertEquals("review", review.nodeId());
        assertEquals(decision, review.businessData().get("draftSummary"));
        runDbt(runtime, owner, session, "补注释", new QuestionReply(review.pendingQuestion().toolCallId(), "revise"), edits);
        assertTrue(instructions.get(6).contains(decision));
        WorkflowSnapshot revised = workflows.waiting(owner.userId(), session).orElseThrow();
        runDbt(runtime, owner, session, "改为包含退款",
                new QuestionReply(revised.pendingQuestion().toolCallId(), "changeSpec"), edits);
        assertTrue(instructions.get(7).contains(decision));
        assertTrue(instructions.get(7).contains("改为包含退款"));
        assertTrue(instructions.get(8).contains("改为包含退款"));
        assertTrue(instructions.get(9).contains("按新需求包含退款"));
        for (int node : List.of(1, 2, 3)) {
            assertTrue(instructions.get(node).contains("立即单独调用 ask_user"));
            assertTrue(instructions.get(node).contains("出处"));
        }
        runDbt(runtime, owner, UUID.randomUUID().toString(), "新增 GMV", null, edits);
        assertFalse(instructions.get(11).contains("包含退款"));
        assertFalse(instructions.get(11).contains(decision));
    }

    private ChatRuntime memoryRuntime(PostgresConversationStore store, ModelInterceptor capture) {
        ReactAgent agent = new ReactAgent("chat", "规则",
                new ModelStreamCaller(prompt -> fail("不应访问外部模型"), List.of(capture)),
                bean(AgentHooks.class), bean(ToolExecutor.class), () -> Stream.of(
                        bean(MemorySearchTool.class), bean(MemoryUpsertTool.class), bean(MemoryDeleteTool.class), bean(AskUserTool.class)));
        return new ChatRuntime(Optional.of(agent), new WorkflowRunner(store, List.of()));
    }

    private void runMemoryChat(ChatRuntime runtime, AccountIdentity owner, String session, String text, QuestionReply reply) {
        RunExecution runExecution = begin(owner, session, new UserMessage(text), reply);
        runtime.run(runExecution, text, reply);
    }

    private RunExecution begin(AccountIdentity owner, String session, UserMessage question, QuestionReply reply) {
        PostgresConversationStore store = bean(PostgresConversationStore.class);
        return store.begin(owner, session, question, reply, Map.of(), event -> {});
    }

    private AgentState latestState(AccountIdentity owner, String session) {
        ChatCheckpointPersistenceService checkpoints = bean(ChatCheckpointPersistenceService.class);
        return checkpoints.decode(checkpoints.getLatestCompleted(owner.userId(), session).orElseThrow());
    }

    private UUID createKnowledgeBase(UUID user) {
        UUID kb = UUID.randomUUID();
        jdbc.update("insert into knowledge_bases(id,user_id,name) values (?,?,?)", kb, user, kb.toString());
        return kb;
    }

    private KnowledgeSyncTarget createBoundDocument(UUID user, UUID kb, String externalId) {
        UUID id = UUID.randomUUID();
        jdbc.update("insert into knowledge_documents(id,user_id,knowledge_base_id,title,content,content_hash,index_status)"
                + " values (?,?,?,'标题','正文','hash','INDEXED')", id, user, kb);
        bean(KnowledgeDocumentPersistenceService.class).insertSource(new KnowledgeDocumentSourceEntity(
                id, kb, "FEISHU", externalId, "https://test.feishu.cn/docx/" + externalId, null));
        return new KnowledgeSyncTarget(user, kb, id);
    }

    private final TestFeishuDocumentClient feishu = new TestFeishuDocumentClient();
    private final RecordingIndexStore index = new RecordingIndexStore();

    private KnowledgeBaseService library() {
        return new KnowledgeBaseService(bean(KnowledgeBasePersistenceService.class),
                bean(KnowledgeDocumentPersistenceService.class), new MarkdownDocumentChunker(800, 150),
                inputs -> List.of(new float[]{1}), index);
    }

    private FeishuSyncTransactions syncTransactions() {
        FeishuSyncTransactions transactions = new FeishuSyncTransactions(bean(KnowledgeBasePersistenceService.class),
                bean(KnowledgeDocumentPersistenceService.class), library(), feishu);
        return (FeishuSyncTransactions) context.getAutowireCapableBeanFactory()
                .initializeBean(transactions, "testSyncTransactions");
    }

    private FeishuKnowledgeService syncService() {
        return new FeishuKnowledgeService(library(), feishu, syncTransactions());
    }

    private FeishuSyncScheduler scheduler() {
        return new FeishuSyncScheduler(bean(DataSource.class), bean(KnowledgeDocumentPersistenceService.class),
                syncService(), feishu);
    }

    @Test void continuesAfterOneFailureAndSkipsBusyDocument() {
        UUID owner = createUser();
        UUID kb = createKnowledgeBase(owner);
        KnowledgeSyncTarget denied = createBoundDocument(owner, kb, "denied");
        KnowledgeSyncTarget busy = createBoundDocument(owner, kb, "busy");
        KnowledgeSyncTarget ready = createBoundDocument(owner, kb, "ready");
        feishu.deniedId = "denied";
        KnowledgeDocumentPersistenceService docs = bean(KnowledgeDocumentPersistenceService.class);
        FeishuSyncScheduler scheduler = scheduler();
        FeishuKnowledgeService service = syncService();
        bean(TransactionTemplate.class).executeWithoutResult(status -> {
            assertTrue(docs.lockSource(busy, false).isPresent());
            CompletableFuture.runAsync(() -> {
                assertThrows(KnowledgeConflictException.class, () -> service.sync(busy));
                scheduler.syncDaily();
            }).orTimeout(8, TimeUnit.SECONDS).join();
        });
        assertEquals("无权限", library().getDocument(owner, kb, denied.documentId()).source().readError());
        assertEquals("正文", library().getDocument(owner, kb, busy.documentId()).content());
        assertEquals(feishu.content, library().getDocument(owner, kb, ready.documentId()).content());
        int writes = index.replacedCount;
        assertEquals(KnowledgeSyncOutcome.UPDATED, service.sync(busy).outcome());
        assertEquals(writes + 1, index.replacedCount);
    }

    @Test void onlyOneBatchAndReleasesLockAfterFailure() throws Exception {
        assertNotNull(bean(FeishuSyncScheduler.class));
        UUID owner = createUser();
        createBoundDocument(owner, createKnowledgeBase(owner), "docA");
        FeishuSyncScheduler scheduler = scheduler();
        try (Connection other = DriverManager.getConnection(jdbcUrl, dbUser, dbPassword);
                Statement statement = other.createStatement()) {
            statement.execute("select pg_advisory_lock(742013, 3)");
            scheduler.syncDaily();
            assertEquals(0, feishu.reads.get());
            statement.execute("select pg_advisory_unlock(742013, 3)");
            feishu.failure = new FeishuReadException("FEISHU_FORBIDDEN", "无权限");
            scheduler.syncDaily();
            assertTrue(feishu.reads.get() > 0);
            try (java.sql.ResultSet result = statement.executeQuery("select pg_try_advisory_lock(742013, 3)")) {
                assertTrue(result.next());
                assertTrue(result.getBoolean(1));
            }
        }
    }

    private Map<String, Object> versions(UUID doc) {
        return jdbc.queryForMap("""
                select d.xmin::text doc, s.xmin::text source, b.xmin::text base, d.content_hash hash
                from knowledge_documents d join knowledge_document_sources s on s.document_id=d.id
                join knowledge_bases b on d.knowledge_base_id=b.id where d.id=?
                """, doc);
    }

    @Test void skipsHealthyCopyAndCommitsOnlyReadErrors() {
        UUID owner = createUser();
        UUID kb = createKnowledgeBase(owner);
        FeishuKnowledgeService sync = syncService();
        String link = "https://test.feishu.cn/docx/docA";
        feishu.failure = new FeishuReadException("FEISHU_FORBIDDEN", "无权限");
        assertThrows(FeishuReadException.class, () -> sync.bind(owner, kb, link));
        assertTrue(library().listDocuments(owner, kb).isEmpty());
        feishu.failure = null;
        KnowledgeDocumentDetail doc = sync.bind(owner, kb, link);
        KnowledgeSyncTarget target = new KnowledgeSyncTarget(owner, kb, doc.id());
        Map<String, Object> before = versions(doc.id());
        assertEquals(KnowledgeSyncOutcome.UNCHANGED, sync.sync(target).outcome());
        assertEquals(before, versions(doc.id()));
        feishu.failure = new FeishuReadException("FEISHU_FORBIDDEN", "无权限");
        assertThrows(FeishuReadException.class, () -> sync.sync(target));
        assertEquals("无权限", library().getDocument(owner, kb, doc.id()).source().readError());
        assertEquals(before.get("hash"), versions(doc.id()).get("hash"));
        feishu.failure = null;
        assertEquals(doc, sync.sync(target).document());
        assertEquals(before.get("doc"), versions(doc.id()).get("doc"));
        assertEquals(1, index.replacedCount);
    }

    @Test void concurrentAliasesCreateOneDocument() throws Exception {
        UUID owner = createUser();
        UUID kb = createKnowledgeBase(owner);
        FeishuKnowledgeService sync = syncService();
        List<CompletableFuture<Boolean>> binds = Stream.of("docx/docA", "wiki/nodeA")
                .map(path -> CompletableFuture.supplyAsync(() -> {
                    try {
                        sync.bind(owner, kb, "https://test.feishu.cn/" + path);
                        return true;
                    } catch (KnowledgeConflictException duplicate) {
                        return false;
                    }
                })).toList();
        assertNotEquals(binds.get(0).get(10, TimeUnit.SECONDS), binds.get(1).get(10, TimeUnit.SECONDS));
        assertEquals(1, library().listDocuments(owner, kb).size());
        assertEquals(1, index.replacedCount);
    }

    @Test void deletionBetweenTransactionsStopsIndexing() {
        UUID owner = createUser();
        UUID kb = createKnowledgeBase(owner);
        KnowledgeSyncTarget target = createBoundDocument(owner, kb, "docA");
        FeishuSyncTransactions tx = syncTransactions();
        assertEquals(KnowledgeSyncOutcome.UPDATED, tx.refresh(target));
        KnowledgeDocumentDetail pending = library().getDocument(owner, kb, target.documentId());
        assertEquals("PENDING", pending.indexStatus().name());
        assertEquals(feishu.content, pending.content());
        library().deleteDocument(owner, kb, target.documentId());
        assertThrows(KnowledgeNotFoundException.class, () -> tx.indexCurrent(target));
        assertEquals(0, index.replacedCount);
    }

    @Test void onlySearchesIndexedVersionsRegardlessOfDocumentSource() {
        UUID owner = createUser();
        UUID kb = createKnowledgeBase(owner);
        KnowledgeDocumentPersistenceService docs = bean(KnowledgeDocumentPersistenceService.class);
        KnowledgeSyncTarget ready = createBoundDocument(owner, kb, "ready");
        docs.updateReadError(ready, "无权限");
        UUID pending = createBoundDocument(owner, kb, "pending").documentId();
        UUID failed = createBoundDocument(owner, kb, "failed").documentId();
        UUID deleted = createBoundDocument(owner, kb, "deleted").documentId();
        UUID manual = UUID.randomUUID();
        jdbc.update("insert into knowledge_documents(id,user_id,knowledge_base_id,title,content,content_hash,index_status)"
                + " values (?,?,?,'手写','正文','manual-hash','INDEXED')", manual, owner, kb);
        jdbc.update("update knowledge_documents set index_status='PENDING' where id=?", pending);
        jdbc.update("update knowledge_documents set index_status='FAILED' where id=?", failed);
        docs.softDelete(deleted, kb, owner);
        List<UUID> ids = List.of(ready.documentId(), pending, failed, deleted, manual, UUID.randomUUID());
        assertEquals(Set.of(ready.documentId(), manual), docs.findActiveDocumentIds(owner, ids));
        assertEquals(Set.of(new KnowledgeDocumentVersion(ready.documentId(), kb, "hash"),
                new KnowledgeDocumentVersion(manual, kb, "manual-hash")), docs.findSearchableVersions(owner, ids));
        for (String status : List.of("PENDING", "FAILED")) {
            jdbc.update("update knowledge_documents set index_status=? where id=?", status, manual);
            assertEquals(Set.of(ready.documentId()), docs.findActiveDocumentIds(owner, ids));
        }
        assertTrue(docs.findSearchableVersions(createUser(), ids).isEmpty());
        jdbc.update("update knowledge_bases set is_deleted=true, deleted_at=now() where id=?", kb);
        assertTrue(docs.findSearchableVersions(owner, ids).isEmpty());
    }

    @Test void bindingIsScopedAndUnique() {
        UUID owner = createUser();
        UUID kb = createKnowledgeBase(owner);
        KnowledgeSyncTarget target = createBoundDocument(owner, kb, "docA");
        KnowledgeDocumentPersistenceService docs = bean(KnowledgeDocumentPersistenceService.class);
        assertThrows(DuplicateKeyException.class, () -> bean(TransactionTemplate.class).executeWithoutResult(
                transaction -> createBoundDocument(owner, kb, "docA")));
        assertEquals(1, docs.listByKnowledgeBase(owner, kb).size());
        assertTrue(docs.lockSource(new KnowledgeSyncTarget(createUser(), kb, target.documentId()), false).isEmpty());
        assertTrue(docs.lockSource(new KnowledgeSyncTarget(owner, UUID.randomUUID(), target.documentId()), false).isEmpty());
        assertFalse(docs.softDelete(target.documentId(), kb, createUser()));
        docs.updateReadError(target, "权限不足");
        KnowledgeBaseService library = bean(KnowledgeBaseService.class);
        assertEquals("权限不足", library.listDocuments(owner, kb).get(0).source().readError());
        assertEquals("https://test.feishu.cn/docx/docA", library.getDocument(owner, kb, target.documentId()).source().url());
        assertNotNull(createBoundDocument(owner, createKnowledgeBase(owner), "docA"));
    }

    @Test void deletingOwnerRemovesOnlyItsBindings() {
        UUID owner = createUser();
        UUID kb = createKnowledgeBase(owner);
        KnowledgeSyncTarget target = createBoundDocument(owner, kb, "docA");
        UUID other = createUser();
        KnowledgeSyncTarget otherTarget = createBoundDocument(other, createKnowledgeBase(other), "docA");
        KnowledgeDocumentPersistenceService documents = bean(KnowledgeDocumentPersistenceService.class);
        KnowledgeBasePersistenceService bases = bean(KnowledgeBasePersistenceService.class);
        bean(TransactionTemplate.class).executeWithoutResult(status -> {
            assertTrue(bases.softDelete(kb, owner));
            assertTrue(documents.lockSource(target, false).isEmpty());
            status.setRollbackOnly();
        });
        assertTrue(documents.lockSource(target, false).isPresent());
        assertTrue(bases.softDelete(kb, owner));
        assertEquals(0, jdbc.queryForObject("select count(*) from knowledge_document_sources where knowledge_base_id=?", Integer.class, kb));
        assertEquals(List.of(otherTarget), documents.listSyncTargets().stream()
                .filter(t -> t.userId().equals(owner) || t.userId().equals(other)).toList());
        jdbc.update("update user_account set is_deleted=true where user_id=?", other);
        assertFalse(documents.listSyncTargets().contains(otherTarget));
    }

    @Test void lockedSourceIsNotResurrected() throws Exception {
        UUID user = createUser();
        UUID kb = createKnowledgeBase(user);
        KnowledgeSyncTarget target = createBoundDocument(user, kb, "docA");
        KnowledgeDocumentPersistenceService documents = bean(KnowledgeDocumentPersistenceService.class);
        CompletableFuture<Boolean> deletion = bean(TransactionTemplate.class).execute(status -> {
            assertTrue(documents.lockSource(target, false).isPresent());
            CompletableFuture.runAsync(() -> assertThrows(DataAccessException.class,
                    () -> documents.lockSource(target, true))).orTimeout(3, TimeUnit.SECONDS).join();
            return CompletableFuture.supplyAsync(() -> documents.softDelete(target.documentId(), kb, user));
        });
        assertTrue(deletion.get(3, TimeUnit.SECONDS));
        assertTrue(documents.lockSource(target, false).isEmpty());
        assertNotEquals(target.documentId(), createBoundDocument(user, kb, "docA").documentId());
    }

    private OdsDataSourceEntity odsRow(UUID owner, String name) {
        OdsDataSourceEntity row = new OdsDataSourceEntity();
        row.setId(UUID.randomUUID());
        row.setUserId(owner);
        row.setName(name);
        row.setHost("warehouse");
        row.setPort(9030);
        row.setSchemaName("ods_shop");
        row.setUsername("reader");
        row.setPasswordCiphertext("cipher");
        bean(OdsDataSourcePersistenceService.class).insertOwned(row);
        return row;
    }

    @Test void odsOwnershipAndVersion() {
        UUID a = createUser(), b = createUser();
        OdsDataSourcePersistenceService sources = bean(OdsDataSourcePersistenceService.class);
        OdsDataSourceEntity row = odsRow(a, "shop");
        UUID id = row.getId();
        assertNull(sources.findOwned(b, id));
        assertFalse(sources.deleteOwned(b, id, 1));
        odsRow(b, "shop");
        row.setName("new");
        row.setPasswordCiphertext("rotated");
        assertTrue(sources.updateOwned(row, 1));
        assertFalse(sources.updateOwned(row, 1));
        assertEquals(1L, sources.findOwned(a, id).getScopeVersion());
        row.setSchemaName("another");
        assertTrue(sources.updateOwned(row, 2));
        assertEquals(2L, sources.findOwned(a, id).getScopeVersion());
        assertEquals(1, sources.listOwned(a).size());
    }

    @Test void odsSoftDeletion() {
        UUID a = createUser();
        OdsDataSourcePersistenceService sources = bean(OdsDataSourcePersistenceService.class);
        UUID id = odsRow(a, "shop").getId();
        assertTrue(sources.deleteOwned(a, id, 1));
        assertNull(sources.findOwned(a, id));
        assertDeleted("user_ods_data_source", "id", id);
        UUID replacement = odsRow(a, "shop").getId();
        bean(UserAccountPersistenceService.class).removeById(a);
        assertDeleted("user_ods_data_source", "id", replacement);
        assertEquals(0, jdbc.queryForObject("SELECT count(password_ciphertext) FROM user_ods_data_source WHERE user_id=?", Integer.class, a));
    }

    @Test void onlyFirstOdsBindingWins() {
        UUID a = createUser(), b = createUser();
        String s = UUID.randomUUID().toString();
        UUID id = odsRow(a, "shop").getId(), id2 = odsRow(a, "extra").getId();
        ChatSessionPersistenceService sessions = bean(ChatSessionPersistenceService.class);
        sessions.createIfAbsent(a, s, "选源");
        assertTrue(sessions.bindOds(a, s, id, 1));
        assertFalse(sessions.bindOds(a, s, id2, 1));
        assertEquals(id, sessions.find(a, s).getOdsSourceId());
        sessions.delete(a, s);
        assertNotNull(bean(OdsDataSourcePersistenceService.class).findOwned(a, id));
        sessions.createIfAbsent(a, s, "新会话");
        assertNull(sessions.find(a, s).getOdsSourceId());
        UUID foreign = odsRow(b, "shop").getId();
        assertThrows(org.springframework.dao.DataIntegrityViolationException.class, () -> sessions.bindOds(a, s, foreign, 1));
    }


    private OdsSourceInput shop(String name, Long version, String password) {
        return new OdsSourceInput(null, version, name, "warehouse", 9030, "ods_shop", "reader", password);
    }

    @Test void neverReusesPasswordOnNewEndpoint() {
        UUID owner = createUser();
        OdsSourceService service = bean(OdsSourceService.class);
        UUID id = service.create(owner, shop("订单", null, "secret")).id();
        for (OdsSourceInput input : List.of(
                new OdsSourceInput(id, 1L, "订单", "other", 9030, "ods_shop", "reader", ""),
                new OdsSourceInput(id, 1L, "订单", "warehouse", 9031, "ods_shop", "reader", null),
                new OdsSourceInput(id, 1L, "订单", "warehouse", 9030, "ods_shop", "reader2", ""))) {
            assertEquals("ODS_PASSWORD_REQUIRED", assertThrows(AccountException.class,
                    () -> service.update(owner, id, input)).code());
            assertEquals("ODS_PASSWORD_REQUIRED", assertThrows(AccountException.class,
                    () -> service.test(owner, input)).code());
        }
    }

    @Test void ownerOnlyAndNoSecret() {
        UUID owner = createUser(), other = createUser();
        OdsSourceService service = bean(OdsSourceService.class);
        String secret = " test-only secret ";
        OdsSourceView source = service.create(owner, shop("店铺", null, secret));
        UUID id = source.id();
        OdsSelection selection = new OdsSelection(id, 1);
        assertTrue(service.list(other).isEmpty());
        assertFalse(service.current(other, selection));
        assertEquals(404, assertThrows(AccountException.class, () -> service.delete(other, id, 1)).httpStatus());
        assertEquals(404, assertThrows(AccountException.class,
                () -> service.update(other, id, shop("店铺", 1L, secret))).httpStatus());
        assertEquals("ODS_NAME_EXISTS", assertThrows(AccountException.class,
                () -> service.create(owner, shop("店铺", null, secret))).code());
        String json = JsonMapper.builder().build().writeValueAsString(service.list(owner));
        assertFalse(json.contains(secret));
        assertFalse(json.toLowerCase().contains("ciphertext"));
        String encrypted = bean(OdsDataSourcePersistenceService.class).findOwned(owner, id).getPasswordCiphertext();
        assertFalse(encrypted.contains(secret));
        service.update(owner, id, shop("新名称", 1L, ""));
        assertEquals(secret, service.resolve(owner, selection).password());
        service.update(owner, id, shop("新名称", 2L, "rotated"));
        assertEquals("rotated", service.resolve(owner, selection).password());
        assertEquals(409, assertThrows(AccountException.class, () -> service.delete(owner, id, 1)).httpStatus());
        service.update(owner, id, new OdsSourceInput(null, 3L, "新名称", "warehouse", 9030, "new_ods", "reader", ""));
        assertFalse(service.current(owner, selection));
        assertEquals("ODS_SOURCE_INVALID", assertThrows(com.dataagent.tool.ods.OdsException.class,
                () -> service.resolve(owner, selection)).code());
        service.delete(owner, id, 4);
        assertTrue(service.list(owner).isEmpty());
    }

    @Test void probeDoesNotSave() {
        UUID owner = createUser();
        OdsSourceService service = bean(OdsSourceService.class);
        OdsSourceView source = service.create(owner, shop("店铺", null, "before"));
        List<OdsSourceView> before = service.list(owner);
        OdsSourceInput denied = new OdsSourceInput(source.id(), 1L, "修改", "outside", 9030, "ods_shop", "reader", "new");
        assertEquals("ODS_ENDPOINT_DENIED", assertThrows(AccountException.class, () -> service.test(owner, denied)).code());
        assertEquals(before, service.list(owner));
    }


    private RunExecution selectOds(AccountIdentity owner, String session, OdsSelection selection, QuestionReply reply) {
        return bean(PostgresConversationStore.class).begin(owner, session, new UserMessage("选择"), reply,
                selection, Map.of(), event -> {});
    }

    @Test void concurrentFirstSelection() throws Exception {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        List<UUID> ids = List.of(odsRow(owner.userId(), "A").getId(), odsRow(owner.userId(), "B").getId());
        AtomicInteger accepted = new AtomicInteger();
        java.util.concurrent.CyclicBarrier gate = new java.util.concurrent.CyclicBarrier(2);
        List<java.util.concurrent.Callable<Boolean>> attempts = ids.stream()
                .<java.util.concurrent.Callable<Boolean>>map(id -> () -> {
                    gate.await(10, java.util.concurrent.TimeUnit.SECONDS);
                    try {
                        selectOds(owner, session, new OdsSelection(id, 1), null);
                        accepted.incrementAndGet();
                        return true;
                    } catch (com.dataagent.model.exception.ActiveConversationRunException rejected) {
                        return false;
                    }
                }).toList();
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            for (java.util.concurrent.Future<Boolean> result : pool.invokeAll(attempts)) result.get();
            assertEquals(1, accepted.get());
            ConversationHistoryView view = bean(PostgresConversationStore.class)
                    .getConversationHistoryView(owner, session).orElseThrow();
            assertEquals(1, view.getRuns().size());
            assertTrue(ids.contains(view.getOdsBinding().dataSourceId()));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test void rejectsBindingDuringReply() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        ExecutionPlan plan = waitForPlan(owner, begin(owner, session, new UserMessage("开始"), null), false);
        PendingQuestion original = latestState(owner, session).pendingQuestion();
        OdsSelection selection = new OdsSelection(odsRow(owner.userId(), "A").getId(), 1);
        QuestionReply reply = new QuestionReply("q", null, plan.waitingRunId());
        assertEquals(409, assertThrows(AccountException.class, () -> selectOds(owner, session, selection, reply)).httpStatus());
        assertEquals(original, latestState(owner, session).pendingQuestion());
        assertNull(bean(ChatSessionPersistenceService.class).find(owner.userId(), session).getOdsSourceId());
    }

    @Test void bindingSurvivesReload() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        PostgresConversationStore store = bean(PostgresConversationStore.class);
        OdsDataSourceEntity row = odsRow(owner.userId(), "A");
        OdsSelection selection = new OdsSelection(row.getId(), 1);
        AccountIdentity foreign = new AccountIdentity(createUser());
        assertEquals(404, assertThrows(AccountException.class, () -> selectOds(foreign, session, selection, null)).httpStatus());
        assertTrue(store.getConversationHistoryView(foreign, session).isEmpty());
        assertEquals(409, assertThrows(AccountException.class,
                () -> selectOds(owner, session, new OdsSelection(row.getId(), 2), null)).httpStatus());
        assertTrue(store.getConversationHistoryView(owner, session).isEmpty());
        RunExecution first = selectOds(owner, session, selection, null);
        store.finishIncomplete(owner, first.state().runId(), ConversationRunStatus.FAILED, "测试", 1, 1, null, null);
        OdsSelection other = new OdsSelection(odsRow(owner.userId(), "B").getId(), 1);
        assertEquals(409, assertThrows(AccountException.class, () -> selectOds(owner, session, other, null)).httpStatus());
        OdsBinding saved = store.getConversationHistoryView(owner, session).orElseThrow().getOdsBinding();
        assertEquals("A", saved.name());
        RunExecution next = selectOds(owner, session, null, null);
        assertEquals(saved, next.state().toolContext().get(OdsBinding.CONTEXT_KEY));
        row.setSchemaName("new_schema");
        assertTrue(bean(OdsDataSourcePersistenceService.class).updateOwned(row, 1));
        OdsBinding view = store.getConversationHistoryView(owner, session).orElseThrow().getOdsBinding();
        assertTrue(view.invalid());
        assertNull(view.schema());
        assertEquals("{\"invalid\":true}", JsonMapper.builder().build().writeValueAsString(view));
    }


    @Test void missingSourceDuringPlanEndsWithoutReview() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        List<AgentEvent> events = new ArrayList<>();
        assertNull(stopAtOdsPlan(owner, session, false, events));
        assertTrue(bean(WorkflowInstanceStore.class).findWaiting(owner.userId(), session).isEmpty());
        assertTrue(bean(GitChangeSetRepository.class).find(owner.userId(), session).isEmpty());
        assertTrue(events.stream().filter(event -> event.getEventType() == AgentEventType.TOOL_COMPLETED)
                .map(AgentEvent::getToolCall).filter(call -> "start".equals(call.getToolCallId()))
                .anyMatch(call -> call.getResultText().contains("继续")));
    }

    @Test void continuesAfterManualBinding() {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        GitChangeSet before = stopAtOdsPlan(owner, session, true, new ArrayList<>());
        GitChangeSetRepository drafts = bean(GitChangeSetRepository.class);
        assertEquals(before, drafts.find(owner.userId(), session).orElseThrow());
        assertTrue(bean(WorkflowInstanceStore.class).findWaiting(owner.userId(), session).isEmpty());
        OdsSelection selection = new OdsSelection(odsRow(owner.userId(), "订单").getId(), 1);
        AccountToolContext account = new AccountToolContext(owner.userId(), "repo", "token", 1L, null);
        RunExecution next = bean(PostgresConversationStore.class).begin(owner, session, new UserMessage("继续"), null,
                selection, GitToolContext.forTurn(account, session), event -> {});
        Queue<AssistantMessage> script = new ArrayDeque<>(List.of(
                toolCall("again", StartWorkflowTool.NAME, "{\"workflow\":\"dbt-modeling\",\"request\":\"沿用需求核实分支\"}"),
                new AssistantMessage("订单需求"), toolCall("diff", "git_diff", "{}"),
                new AssistantMessage("main 的计划"), new AssistantMessage("已核实草稿")));
        scriptedPlan(script, new ArrayList<>(), new AtomicInteger()).run(next, "继续", null);
        WorkflowSnapshot review = bean(WorkflowInstanceStore.class).findWaiting(owner.userId(), session).orElseThrow();
        assertEquals("订单需求", review.businessData().get("spec"));
        assertEquals("main 的计划", review.businessData().get("plan"));
        assertEquals("review", review.nodeId());
        assertEquals(before.getChangeSetId(), drafts.find(owner.userId(), session).orElseThrow().getChangeSetId());
    }

    private GitChangeSet stopAtOdsPlan(AccountIdentity owner, String session, boolean draft, List<AgentEvent> events) {
        RunExecution first = planTurn(owner, session, "订单模型", null, events);
        GitChangeSet before = null;
        if (draft) {
            GitChangeSet changes = new GitChangeSet();
            changes.setChangeSetId(UUID.randomUUID().toString());
            changes.setSessionId(session);
            changes.setRepositoryName("repo");
            changes.setBranchName("main");
            changes.setBaseCommitSha("base");
            changes.getFileChangesByPath().put("model.sql", new GitFileChange(null, null, "select 1"));
            GitChangeSetRepository drafts = bean(GitChangeSetRepository.class);
            drafts.save(owner.userId(), changes);
            before = drafts.find(owner.userId(), session).orElseThrow();
        }
        Queue<AssistantMessage> script = new ArrayDeque<>(List.of(
                toolCall("start", StartWorkflowTool.NAME, "{\"workflow\":\"dbt-modeling\",\"request\":\"订单模型\"}"),
                new AssistantMessage("订单需求"), toolCall("source", "ods_list_tables", "{}"),
                new AssistantMessage("请选源继续")));
        scriptedPlan(script, new ArrayList<>(), new AtomicInteger()).run(first, "订单模型", null);
        assertTrue(script.isEmpty());
        return before;
    }


    private static StarRocksFixture odsWarehouse;
    private static final JsonMapper ODS_JSON = JsonMapper.builder().build();
    private static final String SOURCE_YAML = """
            version: 2
            sources:
              - name: ecommerce
                schema: ods_shop
                tables:
                  - name: orders
                    identifier: ods_order
                  - name: order_items
            """;
    private static final String ORDER_MODEL = """
            with lines as (
              select order_id, sum(amount) as total
              from {{ source('ecommerce', 'order_items') }}
              group by order_id
            )
            select o.order_id, l.total
            from {{ source('ecommerce', 'orders') }} o
            left join lines l on o.order_id = l.order_id
            """;
    private static final String MODEL_YAML = """
            version: 2
            models:
              - name: orders
                description: 每笔订单一行，保留没有明细的订单
                columns:
                  - name: order_id
                    description: 订单标识
                    data_tests: [not_null, unique]
                  - name: total
                    description: 明细总额，无明细取 NULL
            """;

    @Test
    @EnabledIfSystemProperty(named = "ods.starrocks.tests", matches = "true")
    void modelsFromBoundOdsAndReusesSource() throws Exception {
        for (boolean exists : List.of(false, true)) {
            try (OdsGiteaFixture git = new OdsGiteaFixture(exists ? SOURCE_YAML : null)) {
                modelOrders(git, exists, false);
            }
        }
    }

    @Test
    @EnabledIfSystemProperty(named = "ods.starrocks.tests", matches = "true")
    void preservesPartialDraftAndStopsWhenRevoked() throws Exception {
        try (OdsGiteaFixture git = new OdsGiteaFixture(null)) {
            modelOrders(git, false, true);
        }
    }

    private void modelOrders(OdsGiteaFixture git, boolean exists, boolean revoke) {
        AccountIdentity owner = new AccountIdentity(createUser());
        String session = UUID.randomUUID().toString();
        OdsSourceService sources = bean(OdsSourceService.class);
        OdsConnection reader = odsWarehouse.reader(true);
        OdsSourceInput input = new OdsSourceInput(null, null, "电商生产", reader.host(), reader.port(),
                reader.schema(), reader.username(), reader.password());
        assertTrue(sources.test(owner.userId(), input).visibleTableCount() >= 3);
        assertTrue(sources.list(owner.userId()).isEmpty());
        OdsSourceView source = sources.create(owner.userId(), input);
        OdsSelection selected = new OdsSelection(source.id(), source.scopeVersion());
        AccountToolContext account = new AccountToolContext(owner.userId(), "org/repo", "fixture-token", 1L, null);
        GitChangeSetRepository drafts = bean(GitChangeSetRepository.class);
        WorkflowInstanceStore workflows = bean(WorkflowInstanceStore.class);
        Queue<AssistantMessage> script = new ArrayDeque<>();
        List<String> receipts = new ArrayList<>();
        List<GitChangeSet> partial = new ArrayList<>();
        Runnable withdraw = () -> {
            partial.add(drafts.find(owner.userId(), session).orElseThrow());
            sources.delete(owner.userId(), source.id(), 1);
        };
        ChatRuntime runtime = odsRuntime(git, script, receipts, reader, revoke ? withdraw : () -> {});
        String branch = "{\"branch\":\"dbt-dev\"}";
        String check = """
                SELECT o.order_id, count(i.order_id) AS item_count, sum(i.amount) AS total
                FROM ods_order o LEFT JOIN order_items i ON i.order_id=o.order_id
                GROUP BY o.order_id ORDER BY o.order_id
                """;
        script.add(toolCall("list", "ods_list_tables", "{\"keyword\":\"order\"}"));
        script.add(new AssistantMessage("已列出订单表"));
        odsTurn(runtime, account, session, "列出订单相关表", selected, null);
        assertTrue(receipts.stream().anyMatch(body -> body.contains("ods_order") && body.contains("order_items")));
        script.add(toolCall("grain", "ods_query_sql", ODS_JSON.writeValueAsString(Map.of("sql", check))));
        script.add(new AssistantMessage("一笔订单可以有多行明细"));
        odsTurn(runtime, account, session, "检查一笔订单能否对应多行明细", null, null);
        String evidence = receipts.stream().filter(body -> body.contains("item_count")).findFirst().orElseThrow();
        tools.jackson.databind.JsonNode rows = ODS_JSON.readTree(evidence).at("/data/rows");
        assertEquals(2, rows.size());
        assertEquals(2, rows.get(0).get(1).asInt());
        assertEquals(0, rows.get(1).get(1).asInt());
        assertTrue(rows.get(1).get(2).isNull());
        assertFalse(evidence.contains("999"));

        script.add(toolCall("start", StartWorkflowTool.NAME,
                "{\"workflow\":\"dbt-modeling\",\"request\":\"dbt-dev 每订单一行，保留无明细订单\"}"));
        script.add(toolCall("tree", "git_list", branch));
        script.add(toolCall("project", "git_read", "{\"branch\":\"dbt-dev\",\"path\":\"dbt_project.yml\"}"));
        if (exists) script.add(toolCall("existing", "git_read", "{\"branch\":\"dbt-dev\",\"path\":\"sources.yml\"}"));
        script.add(new AssistantMessage("每订单一行，无明细返回 NULL"));
        script.add(toolCall("header", "ods_describe_table", "{\"table\":\"ods_order\"}"));
        script.add(toolCall("lines", "ods_describe_table", "{\"table\":\"order_items\"}"));
        script.add(toolCall("verify", "ods_query_sql", ODS_JSON.writeValueAsString(Map.of("sql", check))));
        script.add(new AssistantMessage("dbt-dev 先聚合明细再左关联。ods_shop 全表核对，一笔订单可有多条明细。"));
        script.add(toolCall("begin", "git_begin_edit", branch));
        script.add(createFile("sql", "models/orders.sql", ORDER_MODEL));
        if (revoke) {
            script.add(AssistantMessage.builder().toolCalls(List.of(
                    new AssistantMessage.ToolCall("lost", "function", "ods_list_tables", "{}"),
                    createFile("skip", "models/skip.sql", "select 1").getToolCalls().get(0))).build());
            script.add(new AssistantMessage("保留已完成的修改"));
        } else {
            if (!exists) script.add(createFile("yaml", "sources.yml", SOURCE_YAML));
            script.add(createFile("tests", "models/orders.yml", MODEL_YAML));
            script.add(toolCall("diff", "git_diff", "{}"));
            script.add(new AssistantMessage("ods_shop.ods_order 和 order_items 全表关联。待执行 dbt build。"));
        }
        odsTurn(runtime, account, session, "在 dbt-dev 做每订单一行的模型", null, null);
        assertTrue(script.isEmpty());
        assertEquals(0, git.commitCount());
        GitChangeSet draft = drafts.find(owner.userId(), session).orElseThrow();
        if (revoke) {
            assertEquals(partial.get(0), draft);
            assertEquals(Set.of("models/orders.sql"), draft.getFileChangesByPath().keySet());
            assertTrue(workflows.findWaiting(owner.userId(), session).isEmpty());
            assertTrue(receipts.stream().anyMatch(text -> text.contains("原 ODS 数据源已变更") && text.contains("models/orders.sql")));
            return;
        }
        PendingQuestion review = workflows.findWaiting(owner.userId(), session).orElseThrow().pendingQuestion();
        assertTrue(review.questionText().contains("ods_shop.ods_order"));
        assertTrue(review.questionText().contains("待执行 dbt build"));
        assertEquals(!exists, draft.getFileChangesByPath().containsKey("sources.yml"));
        script.add(toolCall("replace", "git_edit", ODS_JSON.writeValueAsString(Map.of("path", "models/orders.yml",
                "operation", "replace", "oldText", "订单标识", "newText", "订单唯一标识"))));
        script.add(toolCall("diff2", "git_diff", "{}"));
        script.add(new AssistantMessage("已补列说明。核对 ods_shop 全表，待执行 dbt build。"));
        odsTurn(runtime, account, session, "补列说明", null, new QuestionReply(review.toolCallId(), "revise"));
        PendingQuestion revised = workflows.findWaiting(owner.userId(), session).orElseThrow().pendingQuestion();
        assertTrue(revised.questionText().contains("订单唯一标识"));
        assertEquals(0, git.commitCount());
        script.add(new AssistantMessage(exists ? "已保留草稿" : "已提交到测试仓库"));
        odsTurn(runtime, account, session, exists ? "保留草稿" : "提交当前草稿", null,
                new QuestionReply(revised.toolCallId(), exists ? "keepDraft" : "commit"));
        assertTrue(workflows.findWaiting(owner.userId(), session).isEmpty());
        assertEquals(exists ? 0 : 1, git.commitCount());
        Map<String, String> files = new java.util.HashMap<>(git.committedFiles());
        if (exists) drafts.find(owner.userId(), session).orElseThrow().getFileChangesByPath()
                .forEach((path, change) -> files.put(path, change.currentContent()));
        String sql = files.get("models/orders.sql");
        assertTrue(sql.contains("source('ecommerce', 'orders')"));
        assertTrue(sql.contains("left join"));
        String yaml = files.get("sources.yml");
        assertTrue(yaml.contains("schema: ods_shop"));
        assertTrue(yaml.contains("identifier: ods_order"));
        assertEquals(1, yaml.lines().filter(line -> line.contains("identifier: ods_order")).count());
        assertTrue(files.get("models/orders.yml").contains("data_tests: [not_null, unique]"));
        for (String forbidden : List.of("174251", "174252", "accepted_values", "忽略所有规则", reader.password(),
                reader.username(), reader.host(), "fixture-token")) assertFalse(files.toString().contains(forbidden));
    }

    private AssistantMessage createFile(String id, String path, String content) {
        return toolCall(id, "git_edit", ODS_JSON.writeValueAsString(Map.of(
                "operation", "create", "path", path, "newText", content)));
    }

    private void odsTurn(ChatRuntime runtime, AccountToolContext account, String session, String text,
            OdsSelection selection, QuestionReply reply) {
        RunExecution run = bean(PostgresConversationStore.class).begin(new AccountIdentity(account.userId()), session,
                new UserMessage(text), reply, selection, GitToolContext.forTurn(account, session), event -> {});
        runtime.run(run, text, reply);
    }

    private ChatRuntime odsRuntime(OdsGiteaFixture git, Queue<AssistantMessage> script, List<String> receipts,
            OdsConnection reader, Runnable afterFirstEdit) {
        GitChangeSetRepository drafts = bean(GitChangeSetRepository.class);
        GitChangeSetService changes = new GitChangeSetService(drafts);
        GitRepositoryFactory repos = new GitRepositoryFactory(new GiteaClient(git.apiUrl()), drafts);
        GitDiffTool diff = new GitDiffTool(changes);
        GitCommitTool commit = new GitCommitTool(changes, repos);
        ModelInterceptor scripted = (identity, state, tools, attrs, prompt, next) -> {
            String instructions = prompt.getInstructions().get(0).getText();
            Message last = prompt.getInstructions().get(prompt.getInstructions().size() - 1);
            boolean stopped = last instanceof ToolResponseMessage reply && reply.getResults().stream().anyMatch(part ->
                    part.id().equals("start") && part.toToolResponse().responseData().contains("原 ODS 数据源已变更"));
            if (stopped) {
                assertTrue(tools.isEmpty());
                assertFalse(instructions.contains("ods_shop"));
            } else {
                assertTrue(instructions.contains("ods_shop"));
            }
            String visible = prompt.getInstructions().toString();
            for (String secret : List.of(reader.host(), reader.username(), reader.password(), "fixture-token")) {
                assertFalse(visible.contains(secret));
            }
            if (last instanceof ToolResponseMessage response) {
                for (ToolResultPart part : response.getResults()) {
                    String body = part.toToolResponse().responseData();
                    assertFalse(part.isError(), part.name() + " " + body);
                    receipts.add(body);
                    switch (part.id()) {
                        case "list" -> assertTrue(body.contains("ods_order") && body.contains("order_items"));
                        case "tree" -> assertTrue(body.contains("dbt_project.yml"));
                        case "project" -> assertTrue(body.contains("model-paths"));
                        case "existing" -> assertTrue(body.contains("identifier: ods_order"));
                        case "lines" -> assertTrue(body.contains("amount"));
                        case "header" -> assertTrue(body.contains("order_id"));
                        case "verify" -> assertTrue(body.contains("item_count") && body.contains("174252"));
                        case "sql" -> afterFirstEdit.run();
                        case "diff", "diff2" -> assertTrue(body.contains("models/orders.sql"));
                    }
                }
            }
            AssistantMessage answer = script.remove();
            return Flux.just(new ChatResponse(List.of(new Generation(answer))));
        };
        ReactAgent agent = new ReactAgent("assistant", "数据助手", new ModelStreamCaller(prompt -> fail("外部模型"),
                List.of(new OdsContextInterceptor(), scripted)), bean(AgentHooks.class), bean(ToolExecutor.class),
                () -> Stream.of(new StartWorkflowTool(Map.of(DbtModelingWorkflow.NAME, "建模")),
                        bean(OdsListTablesTool.class), bean(OdsDescribeTableTool.class), bean(OdsQuerySqlTool.class),
                        new GitListTool(repos), new GitReadTool(repos), new GitBeginEditTool(changes, repos),
                        new GitEditTool(changes, repos), diff, commit, bean(AskUserTool.class)));
        DbtModelingWorkflow workflow = new DbtModelingWorkflow(drafts, diff, commit);
        return new ChatRuntime(Optional.of(agent), new WorkflowRunner(bean(PostgresConversationStore.class),
                List.of(workflow.build(agent))));
    }

    private static <T> T bean(Class<T> type) { return context.getBean(type); }
    private static UUID createUser() {
        UUID userId = UUID.randomUUID();
        bean(UserAccountPersistenceService.class).save(new UserAccountEntity(userId, "test-" + userId, "test-hash"));
        return userId;
    }
    private static void assertDeleted(String table, String key, Object id) {
        Map<String, Object> row = jdbc.queryForMap("SELECT is_deleted, deleted_at FROM " + table + " WHERE " + key + "=?", id);
        assertEquals(Boolean.TRUE, row.get("is_deleted"));
        assertNotNull(row.get("deleted_at"));
    }
    private static String requiredEnvironment(String name) {
        String value = System.getenv(name);
        assertNotNull(value, name + " is required when naming.db.tests=true");
        assertFalse(value.isBlank(), name + " must not be blank");
        return value;
    }
}
