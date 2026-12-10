package com.dataagent.app.agent;

import com.dataagent.tool.workflow.StartWorkflowTool;
import com.dataagent.tool.chat.AskUserTool;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.model.persistence.CheckpointState;
import com.dataagent.model.persistence.RunStartContext;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.model.workflow.WorkflowSnapshot.*;
import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.runtime.persistence.Saver;
import com.dataagent.runtime.workflow.WorkflowGraph;
import com.dataagent.runtime.workflow.WorkflowDriver;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import reactor.core.publisher.Flux;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class WorkflowReactResumeTest {
    private final AccountIdentity identity = new AccountIdentity(UUID.randomUUID());
    private final ChatModel model = mock(ChatModel.class);
    private final Saver saver = mock(Saver.class);
    private final ToolCallback read = mock(ToolCallback.class);

    @Test
    void startWorkflowAdvertisesRegisteredNamesAndRejectsUnknownNames() {
        AtomicReference<String> started = new AtomicReference<>();
        StartWorkflowTool tool = new StartWorkflowTool(
                Map.of("report", "生成业务报表", "audit", "审计账目差异"));
        assertThat(tool.getToolDefinition().description()).contains("audit — 审计账目差异", "report — 生成业务报表");
        JsonNode schema = JsonMapper.builder().build()
                .readTree(tool.getToolDefinition().inputSchema());
        assertThat(schema.path("properties").path("workflow").path("enum").toString()).isEqualTo("[\"audit\",\"report\"]");
        assertThatThrownBy(() -> tool.parse("{\"workflow\":\"missing\",\"request\":\"分析\"}"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(started.get()).isNull();
    }

    private ReactAgent agent(int limit) {
        return agentBuilder(limit).build();
    }

    private ReactAgent.Builder agentBuilder(int limit) {
        when(read.getToolDefinition()).thenReturn(ToolDefinition.builder().name("read").description("read").inputSchema("{}").build());
        when(read.getToolMetadata()).thenReturn(ToolMetadata.builder().build());
        when(read.call(anyString(), any())).thenReturn("file");
        return new ReactAgent.Builder().model(model).saver(saver).maxIterations(limit)
                .tools(read, new AskUserTool());
    }

    @Test
    void resumesUnfinishedBatchInOrderAndRetainsIterationBudget() {
        String spec = "refund $1 \\dbt {{ ref('orders') }} {plan}";
        String expectedInput = "需求：" + spec + "\n已有计划：上一版计划\n反馈：";
        AssistantMessage first = batch(call("r1","read","{\"path\":1}"));
        AssistantMessage second = batch(call("prefix","read","{\"path\":0}"), call("q1","ask_user","{\"question\":\"日期？\"}"), call("r2","read","{\"path\":2}"));
        when(model.stream(any(Prompt.class))).thenReturn(output(first), output(second)).thenAnswer(call -> {
            Prompt prompt = call.getArgument(0);
            assertThat(prompt.getInstructions()).filteredOn(UserMessage.class::isInstance)
                    .extracting(message -> message.getText()).containsExactly(expectedInput);
            ToolResponseMessage responses = (ToolResponseMessage) prompt.getInstructions().get(prompt.getInstructions().size()-1);
            assertThat(responses.getResponses()).extracting(ToolResponseMessage.ToolResponse::id).containsExactly("prefix","q1","r2");
            assertThat(responses.getResponses().get(1).responseData()).isEqualTo("退款日");
            return output(new AssistantMessage("计划好了"));
        });
        ReactAgent planner = agentBuilder(3).name("planner").systemPrompt("instructions")
                .instruction("需求：{spec}\n已有计划：{plan}\n反馈：{feedback}")
                .outputKey("plan")
                .build();
        WorkflowGraph graph = new WorkflowGraph("planning", 1, "测试计划生成");
        graph.addNode("plan", planner.asNode());
        graph.addEdge(WorkflowGraph.START, "plan");
        graph.addEdge("plan", WorkflowGraph.END);
        WorkflowDriver driver = new WorkflowDriver(graph);
        WorkflowSnapshot initial = graph.start(Map.of("spec", spec, "plan", "上一版计划"));
        WorkflowSnapshot pause = driver.step(initial, Map.of(), agent -> {
            assertThat(agent).isSameAs(planner);
            return agent.nodeRunner(identity, "session", "run1", Map.of(), event -> {});
        });
        assertThat(pause.visitId()).isEqualTo(initial.visitId());
        assertThat(pause.activeReact().agentName()).isEqualTo("planner");
        assertThat(pause.activeReact().iterations()).isEqualTo(2);
        assertThat(pause.activeReact().messages()).last().isInstanceOf(AssistantMessage.class);
        assertThat(pause.data()).containsEntry("plan", "上一版计划").doesNotContainKeys("input", "output");
        assertThat(pause.activeReact().messages()).extracting(message -> message.getText()).contains(expectedInput);
        verify(read).call(eq("{\"path\":0}"),any());
        verify(read,never()).call(eq("{\"path\":2}"),any());
        PendingQuestion pending = pause.pending();
        Answer answer = new Answer(new QuestionReply(pending.interruptionId(),"q1"),"退款日","now");
        WorkflowSnapshot done = driver.step(pause.withAnswer(answer), Map.of(),
                agent -> agent.nodeRunner(identity, "session", "run2", Map.of(), event -> {}));
        assertThat(done.node()).isEqualTo(WorkflowGraph.END);
        assertThat(done.data()).containsEntry("plan", "计划好了").doesNotContainKey("output");
        assertThat(initial.data()).containsEntry("plan", "上一版计划");
        verify(read).call(eq("{\"path\":0}"),any());
        verify(read).call(eq("{\"path\":1}"),any());
        verify(read).call(eq("{\"path\":2}"),any());
        verifyNoInteractions(saver);
        assertThatThrownBy(() -> agent(2).nodeRunner(identity,"session","run3",Map.of(),event -> {})
                .run(new ReactFrame("visit","planner",List.of(new AssistantMessage("history")),2),null,null,
                        "plan")).hasMessageContaining("轮次");
        verify(model,times(3)).stream(any(Prompt.class));
    }

    @Test
    void mixedWorkflowStartCallsExecuteOnlyThePrefix() {
        String arguments = "{\"workflow\":\"report\",\"request\":\"refund\"}";
        AssistantMessage mixed = batch(call("a","read","{\"order\":1}"),call("h1","startWorkFlow", arguments),call("b","read","{\"order\":2}"));
        AssistantMessage workflowStartBatch = batch(call("h2","startWorkFlow", arguments));
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            ToolCallingChatOptions options = (ToolCallingChatOptions) prompt.getOptions();
            assertThat(options.getToolCallbacks()).map(ToolCallback::getToolDefinition)
                    .filteredOn(definition -> StartWorkflowTool.NAME.equals(definition.name())).singleElement()
                    .satisfies(definition -> assertThat(definition.description())
                            .contains("dbt-modeling — 开发模型", "report — 生成报表"));
            return output(mixed);
        }).thenReturn(output(workflowStartBatch));
        AtomicReference<String> request = new AtomicReference<>();
        agentBuilder(3).tools(read, new AskUserTool(), new StartWorkflowTool(Map.of("dbt-modeling", "开发模型", "report", "生成报表"))).build().streamAdmitted(identity,"生成退款报表","session",Map.of(),null,
                new RunStartContext("run", CheckpointState.empty(),false),Runnable::run,
                Map.of("dbt-modeling", (confirmed,events,sequence,iteration,history,assistantSequence,receipts) -> { throw new AssertionError("wrong workflow"); },
                        "report", (confirmed,events,sequence,iteration,history,assistantSequence,receipts) -> request.set(confirmed))).blockLast();
        assertThat(request).hasValue("refund");
        verify(read).call(eq("{\"order\":1}"),any());
        verify(read,never()).call(eq("{\"order\":2}"),any());
        verify(saver,never()).begin(any(),any(),any(),any());
        verify(saver,never()).finishCompleted(any(),any(),anyInt(),anyInt(),any(),any());
    }

    @Test
    void workflowStartKeepsTheResolvedChatQuestionAndToolReceipts() {
        PendingQuestion question = new PendingQuestion("old", "q", "哪天？", List.of());
        AssistantMessage asked = batch(call("q", "ask_user", "{\"question\":\"哪天？\"}"));
        CheckpointState before = new CheckpointState(new CheckpointState.SystemState(
                List.of(new org.springframework.ai.chat.messages.SystemMessage("规则"), asked), question),
                Map.of("prior", "preserved"));
        when(model.stream(any(Prompt.class))).thenReturn(output(batch(call("h", "startWorkFlow", "{\"workflow\":\"dbt-modeling\",\"request\":\"按退款日\"}"))));
        AtomicReference<CheckpointState> handed = new AtomicReference<>();
        agentBuilder(2).tools(new AskUserTool(), new StartWorkflowTool(Map.of("dbt-modeling", "开发模型"))).build().streamAdmitted(identity, "退款日", "session", Map.of(), new QuestionReply("old", "q"),
                new RunStartContext("r", before, true), Runnable::run,
                Map.of("dbt-modeling", (confirmed, events, sequence, iteration, history, assistantSequence, receipts) -> handed.set(history))).blockLast();
        assertThat(handed.get().businessData()).containsEntry("prior","preserved");
        assertThat(handed.get().system().pendingQuestion()).isNull();
        assertThat(handed.get().system().messages()).hasSize(5);
        ToolResponseMessage result = (ToolResponseMessage) handed.get().system().messages().get(2);
        assertThat(result.getResponses().get(0).responseData()).isEqualTo("退款日");
    }

    @Test
    void resumingABatchCanStartTheWorkflowWithoutReplayingThePrefix() {
        String args = "{\"workflow\":\"report\",\"request\":\"refund\"}";
        AssistantMessage batch = batch(call("a", "read", "{\"n\":1}"),
                call("q", "ask_user", "{\"question\":\"哪周？\"}"),
                call("start", "startWorkFlow", args), call("tail", "read", "{\"n\":2}"));
        when(model.stream(any(Prompt.class))).thenReturn(output(batch));
        ReactAgent.Builder builder = agentBuilder(2).tools(read, new AskUserTool(),
                new StartWorkflowTool(Map.of("report", "生成报表")));
        AtomicReference<CheckpointState> handoffState = new AtomicReference<>();
        Map<String, ReactAgent.WorkflowStarter> workflows = Map.of("report",
                (request, events, sequence, iteration, checkpoint, assistantSequence, receipts) -> {
                    handoffState.set(checkpoint);
                    assertThat(receipts).extracting(org.springframework.ai.chat.messages.part.ToolResultPart::id)
                            .containsExactly("start", "tail");
                });
        builder.build().streamAdmitted(identity, "生成报表", "session", Map.of(), null,
                new RunStartContext("r1", CheckpointState.empty(), false), Runnable::run, workflows).blockLast();
        org.mockito.ArgumentCaptor<CheckpointState> stored = org.mockito.ArgumentCaptor.forClass(CheckpointState.class);
        verify(saver).finishCompleted(eq(identity), eq("r1"), anyInt(), anyInt(), stored.capture(), any());
        PendingQuestion question = stored.getValue().system().pendingQuestion();
        assertThat(question.toolCallId()).isEqualTo("q");
        builder.build().streamAdmitted(identity, "上周", "session", Map.of(),
                new QuestionReply(question.interruptionId(), "q"), new RunStartContext("r2", stored.getValue(), true),
                Runnable::run, workflows).blockLast();
        List<org.springframework.ai.chat.messages.Message> messages = handoffState.get().system().messages();
        ToolResponseMessage response = (ToolResponseMessage) messages.get(messages.size() - 1);
        assertThat(response.getResponses()).extracting(ToolResponseMessage.ToolResponse::id)
                .containsExactly("a", "q", "start", "tail");
        verify(read).call(eq("{\"n\":1}"), any());
        verify(read, never()).call(eq("{\"n\":2}"), any());
        verify(model).stream(any(Prompt.class));
    }

    @Test
    void limitsPublishedToolsAndRejectsFabricatedCalls() {
        when(model.stream(any(Prompt.class))).thenAnswer(call -> {
            Prompt prompt = call.getArgument(0);
            ToolCallingChatOptions options = (ToolCallingChatOptions) prompt.getOptions();
            assertThat(options.getToolCallbacks()).extracting(tool -> tool.getToolDefinition().name()).containsExactly("ask_user");
            return output(batch(call("r","read","{}")));
        });
        assertThatThrownBy(() -> agentBuilder(2).tools(new AskUserTool()).build().nodeRunner(identity,"s","r",Map.of(),event -> {})
                .run(new ReactFrame("v","analyst",List.of(),0),null,null,"in"))
                .isInstanceOf(IllegalArgumentException.class);
        verify(read,never()).call(anyString(),any());
    }

    private static AssistantMessage batch(ToolCall... calls) {
        return AssistantMessage.builder().toolCalls(List.of(calls)).build();
    }
    private static ToolCall call(String id,String name,String arguments) { return new ToolCall(id,"function",name,arguments); }
    private static Flux<ChatResponse> output(AssistantMessage assistant) {
        return Flux.just(new ChatResponse(List.of(new Generation(assistant))));
    }
}
