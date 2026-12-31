package com.dataagent.app.workflow;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AcceptedRun;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.RunContext;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.runtime.agent.ChatRuntime;
import com.dataagent.runtime.agent.ModelStreamCaller;
import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.runtime.hook.AgentHooks;
import com.dataagent.runtime.interceptor.ModelInterceptor;
import com.dataagent.runtime.toolexecutor.ToolExecutor;
import com.dataagent.runtime.workflow.AbstractWorkflowDefinition;
import com.dataagent.runtime.workflow.WorkflowGraph;
import com.dataagent.runtime.workflow.WorkflowRunner;
import com.dataagent.tool.chat.AskUserTool;
import com.dataagent.tool.memory.MemoryDeleteTool;
import com.dataagent.tool.memory.MemoryUpsertTool;
import com.dataagent.tool.workflow.StartWorkflowTool;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.execution.DefaultToolExecutionExceptionProcessor;
import reactor.core.publisher.Flux;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class ExplorationWorkflowsTest {

    @Test
    void registersExplorationWorkflowsInStartWorkflowEnumAndIsolatesToolsAndPrompts() {
        RepoExplorationWorkflow repoWorkflow = new RepoExplorationWorkflow();
        DataExplorationWorkflow dataWorkflow = new DataExplorationWorkflow();
        List<AbstractWorkflowDefinition> definitions = List.of(repoWorkflow, dataWorkflow);

        StartWorkflowTool startTool = new StartWorkflowTool(Map.of(
                repoWorkflow.workflowName(), repoWorkflow.description(),
                dataWorkflow.workflowName(), dataWorkflow.description(),
                DbtModelingWorkflow.NAME, "dbt"));
        JsonNode enumNode = JsonMapper.shared().readTree(startTool.getToolDefinition().inputSchema())
                .at("/properties/workflow/enum");
        assertEquals("[\"data-explorer\",\"dbt-modeling\",\"repo-explorer\"]", enumNode.toString());

        List<Prompt> capturedPrompts = new ArrayList<>();
        List<Set<String>> capturedToolNames = new ArrayList<>();
        Queue<AssistantMessage> replies = new ArrayDeque<>(List.of(
                AssistantMessage.builder().toolCalls(List.of(new ToolCall("w1", "function", StartWorkflowTool.NAME,
                        "{\"workflow\":\"repo-explorer\",\"request\":\"查找退款模型路径\"}"))).build(),
                new AssistantMessage("位于 models/refunds.sql"),
                AssistantMessage.builder().toolCalls(List.of(new ToolCall("w2", "function", StartWorkflowTool.NAME,
                        "{\"workflow\":\"data-explorer\",\"request\":\"核实退款金额口径\"}"))).build(),
                AssistantMessage.builder().toolCalls(List.of(new ToolCall("ask-1", "function", AskUserTool.NAME,
                        "{\"question\":\"按申请时间还是成功时间？\",\"options\":[\"申请时间\",\"成功时间\"]}"))).build(),
                new AssistantMessage("成功退款口径：按 refund_succeeded_at 汇总"),
                new AssistantMessage("最终答复：models/refunds.sql 按成功时间汇总")));

        ModelInterceptor inspector = (identity, state, tools, attributes, prompt, next) -> {
            capturedPrompts.add(prompt);
            ToolCallingChatOptions options = (ToolCallingChatOptions) prompt.getOptions();
            Set<String> names = Set.copyOf(options.getToolCallbacks().stream()
                    .map(callback -> callback.getToolDefinition().name()).toList());
            capturedToolNames.add(names);
            return Flux.just(new ChatResponse(List.of(new Generation(replies.remove()))));
        };

        List<AgentTool> allTools = List.of(
                startTool, new AskUserTool(),
                new StubAgentTool("git_list"), new StubAgentTool("git_read"), new StubAgentTool("git_search"),
                new StubAgentTool("git_diff"), new StubAgentTool("git_edit"), new StubAgentTool("git_commit"),
                new StubAgentTool("ods_query"), new StubAgentTool("query_metrics"), new StubAgentTool("query_sql"),
                new StubAgentTool("search_knowledge"), new StubAgentTool("memory_search"),
                new StubAgentTool(MemoryUpsertTool.NAME), new StubAgentTool(MemoryDeleteTool.NAME),
                new StubAgentTool("read_skill"),
                new StubAgentTool("run_python"), new StubAgentTool("current_time"), new StubAgentTool("convert_time_zone"));

        AgentHooks hooks = new AgentHooks(List.of());
        ToolExecutor executor = new ToolExecutor(new DefaultToolExecutionExceptionProcessor(false), hooks, List.of());
        ReactAgent main = new ReactAgent("runtime-assistant", "主提示词包含 startWorkFlow 指引",
                new ModelStreamCaller(prompt -> fail("模型请求已由拦截器接管"), List.of(inspector)),
                hooks, executor, allTools::stream);
        WorkflowTestConversationStore store = new WorkflowTestConversationStore();
        List<WorkflowGraph> graphs = definitions.stream().map(definition -> definition.build(main)).toList();
        ChatRuntime runtime = new ChatRuntime(Optional.of(main), new WorkflowRunner(store, graphs), store);

        AccountIdentity account = new AccountIdentity(UUID.randomUUID());
        List<AgentEvent> firstTurnEvents = new ArrayList<>();
        runtime.run(new AcceptedRun(new RunContext(account, "s1", "r1", Map.of()), null),
                "查退款模型和口径", firstTurnEvents::add);
        assertFalse(store.checkpoint.inWorkflow());
        assertNull(store.workflow);
        assertEquals(StartWorkflowTool.QUESTION_KIND, store.checkpoint.pendingQuestion().questionKind());
        assertEquals("w1", store.checkpoint.pendingQuestion().toolCallId());

        runtime.run(new AcceptedRun(new RunContext(account, "s1", "r1-confirm", Map.of()), store.claimWaitingChat()),
                StartWorkflowTool.CONFIRM_REPLY, firstTurnEvents::add);

        assertEquals(RepoExplorationWorkflow.ALLOWED_TOOLS, capturedToolNames.get(1));
        assertFalse(capturedPrompts.get(1).getInstructions().get(0).getText().contains("startWorkFlow"));
        assertEquals("查找退款模型路径", capturedPrompts.get(1).getUserMessage().getText());
        assertFalse(store.checkpoint.inWorkflow());
        assertEquals(StartWorkflowTool.QUESTION_KIND, store.checkpoint.pendingQuestion().questionKind());
        assertEquals("w2", store.checkpoint.pendingQuestion().toolCallId());

        runtime.run(new AcceptedRun(new RunContext(account, "s1", "r2-confirm", Map.of()), store.claimWaitingChat()),
                StartWorkflowTool.CONFIRM_REPLY, firstTurnEvents::add);

        assertEquals(DataExplorationWorkflow.ALLOWED_TOOLS, capturedToolNames.get(3));
        assertFalse(capturedToolNames.get(3).contains("run_python"));
        assertFalse(capturedToolNames.get(3).contains("git_edit"));
        assertFalse(capturedToolNames.get(3).contains(MemoryUpsertTool.NAME));
        assertFalse(capturedToolNames.get(3).contains(MemoryDeleteTool.NAME));

        assertTrue(store.checkpoint.inWorkflow());
        assertNotNull(store.checkpoint.getActiveWorkflow());
        assertNotNull(store.workflow);
        assertEquals(store.workflow.instanceId(), store.checkpoint.activeWorkflowInstanceId());
        assertEquals("ask-1", store.checkpoint.pendingQuestion().toolCallId());

        List<AgentEvent> secondTurnEvents = new ArrayList<>();
        runtime.run(new AcceptedRun(new RunContext(account, "s1", "r3", Map.of()), store.claimWaitingChat()),
                "成功时间", secondTurnEvents::add);

        assertEquals(DataExplorationWorkflow.ALLOWED_TOOLS, capturedToolNames.get(4));
        assertFalse(capturedPrompts.get(4).getInstructions().get(0).getText().contains("startWorkFlow"));
        ToolResponseMessage summaryReceipt = capturedPrompts.get(5).getInstructions().stream()
                .filter(ToolResponseMessage.class::isInstance)
                .map(ToolResponseMessage.class::cast)
                .reduce((previous, latest) -> latest)
                .orElseThrow();
        assertEquals("w2", summaryReceipt.getResults().get(0).id());
        assertEquals("成功退款口径：按 refund_succeeded_at 汇总",
                summaryReceipt.getResults().get(0).toToolResponse().responseData());

        assertNull(store.checkpoint.getPendingToolBatch());
        assertFalse(store.checkpoint.inWorkflow());
        assertNull(store.checkpoint.activeWorkflowInstanceId());
        assertEquals("最终答复：models/refunds.sql 按成功时间汇总", store.answer.getText());
    }
}
