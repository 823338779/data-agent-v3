package com.dataagent.app.workflow;

import com.dataagent.model.workflow.PendingQuestion;
import com.dataagent.model.workflow.WorkflowFeedback;
import com.dataagent.runtime.workflow.ChildAgent;
import com.dataagent.runtime.workflow.HumanInTheLoopHook;
import com.dataagent.runtime.workflow.StaleWorkflowFeedbackException;
import com.dataagent.runtime.workflow.StateGraph;
import com.dataagent.tool.workflow.AskUserTool;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class AskUserInterruptionTest {
    @Test
    void settlesChatBatchWithoutGraph() {
        AssistantMessage.ToolCall write = call("W1", "write", "{}");
        AssistantMessage.ToolCall ask = question("Q7");
        PendingQuestion.Review questionReview = new PendingQuestion.Review(ask.id(), ask.name(), ask.arguments(), List.of("RESPONDED"));
        PendingQuestion pending = new PendingQuestion("i","Q7","哪周？",List.of(),List.of(
                new PendingQuestion.Review("W1","write","{}", List.of("APPROVED","EDITED","REJECTED")), questionReview));
        List<Message> history = List.of(batch(write, ask));
        List<ToolCallback> available = List.of(tool("write", new AtomicInteger()));
        HumanInTheLoopHook hook = new HumanInTheLoopHook(Map.of("write", List.of(WorkflowFeedback.Result.APPROVED)));
        List<AssistantMessage.ToolCall> dispatched = new ArrayList<>();
        HumanInTheLoopHook.BatchExecutor execute = (calls, approved) -> {
            assertThat(approved).containsExactlyElementsOf(calls);
            dispatched.addAll(calls);
            return calls.stream().map(c -> org.springframework.ai.chat.messages.part.ToolResultPart.of(
                    new ToolResponseMessage.ToolResponse(c.id(),c.name(),"ok"))).toList();
        };
        WorkflowFeedback.Decision answer = new WorkflowFeedback.Decision("Q7","ask_user",WorkflowFeedback.Result.RESPONDED,null,"上周");
        WorkflowFeedback.Decision edit = new WorkflowFeedback.Decision("W1","write",WorkflowFeedback.Result.EDITED,"{\"n\":2}",null);
        for (List<WorkflowFeedback.Decision> invalid : List.of(List.of(answer), List.of(edit, answer, answer),
                List.of(edit, new WorkflowFeedback.Decision("Q7","ask_user",WorkflowFeedback.Result.RESPONDED,null," ")),
                List.of(answer, new WorkflowFeedback.Decision("W1","write",WorkflowFeedback.Result.EDITED,"[]",null)))) {
            assertThatThrownBy(() -> hook.resumeChatBatch(history,pending,new WorkflowFeedback("i","Q7",invalid),
                    "",Instant.EPOCH,available,execute)).isInstanceOf(IllegalArgumentException.class);
        }
        PendingQuestion simple = new PendingQuestion("i","Q7","哪周？", List.of(), List.of(questionReview));
        assertThatThrownBy(() -> hook.resumeChatBatch(history,simple,new WorkflowFeedback("i","Q7"),
                "上周",Instant.EPOCH,available,execute)).hasMessageContaining("新的审批");
        WorkflowFeedback.Decision reject = new WorkflowFeedback.Decision("W1","write",WorkflowFeedback.Result.REJECTED,null,null);
        hook.resumeChatBatch(history,pending,new WorkflowFeedback("i","Q7",List.of(reject,answer)),"",Instant.EPOCH,available,execute);
        assertThat(dispatched).isEmpty();
        List<Message> messages = hook.resumeChatBatch(history,pending,new WorkflowFeedback("i","Q7",List.of(answer,edit)),
                "",Instant.EPOCH,available,execute);
        assertThat(dispatched).containsExactly(call("W1","write","{\"n\":2}"));
        ToolResponseMessage result = (ToolResponseMessage) messages.get(messages.size()-1);
        assertThat(result.getResults()).extracting(r -> r.id()).containsExactly("W1","Q7");
        assertThat(result.getResponses().get(1).responseData()).isEqualTo("上周");
    }
    private final AtomicInteger reads = new AtomicInteger();
    private final AtomicInteger asks = new AtomicInteger();
    private final List<ToolCallback> tools = List.of(tool("read", reads), tool("ask_user", asks),
            tool("finish", new AtomicInteger()));
    private final ArrayDeque<AssistantMessage> script = new ArrayDeque<>();
    private final List<List<Message>> prompts = new ArrayList<>();
    private final ChildAgent child = new ChildAgent((messages, available) -> {
        prompts.add(messages);
        return script.remove();
    }, tools, "finish");

    @Test
    void resumesTheSameQuestionOnARebuiltGraphAndRoutesOnlyAfterCompletion() {
        AtomicInteger entries = new AtomicInteger();
        AtomicInteger routes = new AtomicInteger();
        Instant now = Instant.parse("2026-12-06T00:00:00Z");
        script.add(batch(question("same-id")));
        script.add(batch(question("same-id")));
        script.add(batch(call("done", "finish", "{}")));

        StateGraph.Checkpoint first = echoGraph(entries, routes).invoke(Map.of("input", "你好"));
        WorkflowFeedback firstId = feedback(first);
        StateGraph.CompiledGraph rebuilt = echoGraph(entries, routes);
        StateGraph.Checkpoint restored = StateGraph.Checkpoint.restore(first.snapshot());
        assertThat(rebuilt.resume(restored)).isEqualTo(restored);
        StateGraph.Checkpoint second = rebuilt.resume(restored.withReply(firstId, "再解释一下", now));
        assertThat(second.nextNode()).isEqualTo("ask");
        assertThat(routes).hasValue(0);
        assertThat(feedback(second).toolCallId()).isEqualTo(firstId.toolCallId());
        assertThatThrownBy(() -> second.withReply(firstId, "旧回复", now))
                .isInstanceOf(StaleWorkflowFeedbackException.class);
        assertThat(rebuilt.resume(second)).isEqualTo(second);

        StateGraph.Checkpoint done = rebuilt.resume(second.withReply(feedback(second), "确认", now));
        assertThat(done.nextNode()).isEqualTo(StateGraph.END);
        assertThat(done.state()).containsEntry("output", "{}").doesNotContainKeys("child", "childRef", "pendingQuestion");
        assertThatThrownBy(() -> StateGraph.Checkpoint.restore(done.snapshot()).withReply(feedback(second), "重发", now))
                .isInstanceOf(StaleWorkflowFeedbackException.class);
        assertThat(entries).hasValue(1);
        assertThat(routes).hasValue(1);
        assertThat(prompts).hasSize(3);
        ToolResponseMessage result = (ToolResponseMessage) prompts.get(2).get(4);
        assertThat(result.getResults().get(0).id()).isEqualTo("same-id");
        assertThat(result.getResults().get(0).toToolResponse().responseData()).isEqualTo("确认");
    }

    private StateGraph.CompiledGraph echoGraph(AtomicInteger entries, AtomicInteger routes) {
        ChildAgent echo = new ChildAgent((messages, available) -> {
            prompts.add(messages);
            return script.remove();
        }, List.of(new AskUserTool(), tool("finish", new AtomicInteger())), "finish");
        return new StateGraph()
                .addEdge(StateGraph.START, "ask")
                .addNode("ask", echo, state -> {
                    entries.incrementAndGet();
                    return List.of(new UserMessage((String) state.get("input")));
                }, "output")
                .addConditionalEdges("ask", state -> {
                    routes.incrementAndGet();
                    return (String) state.get("output");
                }, Map.of("{}", StateGraph.END))
                .compile();
    }

    private static WorkflowFeedback feedback(StateGraph.Checkpoint checkpoint) {
        PendingQuestion question = PendingQuestion.fromWorkflow(checkpoint.state());
        return new WorkflowFeedback(question.interruptionId(), question.toolCallId());
    }

    @Test
    void pausesWholeBatchBeforeAnyCallbackAndSettlesOriginalCallOnce() {
        script.add(batch(call("R1","read","{}"), question("K7")));
        var waiting = child.run("analyze",List.of(new UserMessage("分析")),Map.of(),List.of());
        assertThat(reads).hasValue(0);
        assertThat(asks).hasValue(0);
        script.add(batch(call("F1","finish","{}")));
        var state = respond(waiting);
        var done = child.run("analyze",List.of(new UserMessage("重复消息")),state,List.of());
        assertThat(done.arguments()).isEqualTo("{}");
        assertThat(reads).hasValue(1);
        assertThat(asks).hasValue(0);
        var messages = prompts.get(1);
        assertThat(messages).hasSize(3);
        var batch = (AssistantMessage) messages.get(1);
        assertThat(batch.getToolCalls()).extracting(AssistantMessage.ToolCall::id).containsExactly("R1","K7");
        var results = ((ToolResponseMessage) messages.get(2)).getResults();
        assertThat(results).extracting(r -> r.id()).containsExactly("R1","K7");
        assertThat(results.get(1).toToolResponse().responseData()).isEqualTo("用户原文");
        assertThat(results.get(1).isError()).isFalse();
    }

    @Test
    void twoAsksRegenerateOneQuestionWithoutExecutingSiblings() {
        script.add(batch(question("K1"),call("R","read","{}"),question("K2")));
        script.add(batch(question("K7")));
        var result = child.run("analyze",List.of(new UserMessage("分析")),Map.of(),List.of());
        assertThat(((Map<?,?>) result.waiting().get("pendingQuestion")).get("toolCallId")).isEqualTo("K7");
        assertThat(prompts).hasSize(2);
        assertThat(reads).hasValue(0);
        assertThat(asks).hasValue(0);
    }

    @Test
    void restoredInterruptionUsesSavedPolicyEvenWhenNewAgentCannotAsk() {
        script.add(batch(question("K7")));
        var waiting = child.run("analyze", List.of(new UserMessage("分析")), Map.of(), List.of());
        var finish = tool("finish", new AtomicInteger());
        var restarted = new ChildAgent((messages, available) -> {
            assertThat(available).containsExactly(finish);
            var result = (ToolResponseMessage) messages.get(messages.size() - 1);
            assertThat(result.getResults().get(0).toToolResponse().responseData()).isEqualTo("用户原文");
            return batch(call("F", "finish", "{}"));
        }, List.of(finish), "finish");
        assertThat(restarted.run("analyze", List.of(), respond(waiting), List.of()).arguments()).isEqualTo("{}");
        assertThat(asks).hasValue(0);
    }

    @Test
    void validatesChildVersionSavedPolicyAndCallBeforeResuming() {
        script.add(batch(question("K7")));
        var state = respond(child.run("analyze",List.of(new UserMessage("分析")),Map.of(),List.of()));
        state.put("nextNode","analyze");
        ChildAgent.verifyCheckpoint(state);
        var wrongRef = new LinkedHashMap<>(state);
        wrongRef.put("childRef",Map.of("childThreadId","other","childCheckpointId","C1"));
        assertThatThrownBy(() -> ChildAgent.verifyCheckpoint(wrongRef)).isInstanceOf(IllegalStateException.class);
        @SuppressWarnings("unchecked")
        var snapshot = new LinkedHashMap<>((Map<String,Object>) state.get("child"));
        @SuppressWarnings("unchecked")
        var interruption = new LinkedHashMap<>((Map<String,Object>) snapshot.get("interruption"));
        interruption.put("allowedDecisions",List.of("APPROVED"));
        snapshot.put("interruption",interruption);
        state.put("child",snapshot);
        assertThatThrownBy(() -> ChildAgent.verifyCheckpoint(state)).isInstanceOf(IllegalStateException.class);
        assertThat(prompts).hasSize(1);
    }

    @Test
    void childValidatesWholeReviewBeforeDispatchAndReturnsHumanResultsInOrder() {
        HumanInTheLoopHook review = new HumanInTheLoopHook(Map.of("read", List.of(WorkflowFeedback.Result.EDITED,
                WorkflowFeedback.Result.APPROVED, WorkflowFeedback.Result.REJECTED)));
        ChildAgent reviewed = new ChildAgent((messages, available) -> {
            prompts.add(messages);
            return script.remove();
        }, tools, "finish", review);
        script.add(batch(call("R1", "read", "{}"), question("Q"), call("R2", "read", "{}")));
        ChildAgent.Result waiting = reviewed.run("node", List.of(new UserMessage("开始")), Map.of(), List.of());
        Map<String, Object> state = respond(waiting);
        WorkflowFeedback.Decision approve = new WorkflowFeedback.Decision("R1", "read", WorkflowFeedback.Result.APPROVED, null, null);
        WorkflowFeedback.Decision answer = new WorkflowFeedback.Decision("Q", "ask_user", WorkflowFeedback.Result.RESPONDED, null, "回答");
        WorkflowFeedback.Decision reject = new WorkflowFeedback.Decision("R2", "read", WorkflowFeedback.Result.REJECTED, null, "跳过");
        List<List<WorkflowFeedback.Decision>> invalid = List.of(List.of(approve, answer), List.of(approve, answer, approve),
                List.of(approve, reject, new WorkflowFeedback.Decision("Q", "ask_user", WorkflowFeedback.Result.APPROVED, null, null)),
                List.of(approve, answer, new WorkflowFeedback.Decision("R2", "read", WorkflowFeedback.Result.EDITED, "{} {}", null)));
        for (List<WorkflowFeedback.Decision> decisions : invalid) {
            state.put("reviewDecisions", decisions);
            assertThatThrownBy(() -> reviewed.run("node", List.of(), state, List.of())).isInstanceOf(RuntimeException.class);
            assertThat(reads).hasValue(0);
            assertThat(prompts).hasSize(1);
        }
        state.put("reviewDecisions", List.of(reject, approve, answer));
        script.add(batch(call("F", "finish", "{}")));
        reviewed.run("node", List.of(), state, List.of());
        assertThat(reads).hasValue(1);
        assertThat(asks).hasValue(0);
        ToolResponseMessage result = (ToolResponseMessage) prompts.get(1).get(2);
        assertThat(result.getResults()).extracting(r -> r.id()).containsExactly("R1", "Q", "R2");
        assertThat(result.getResponses().get(1).responseData()).isEqualTo("回答");
        assertThat(result.getResults().get(2).isError()).isTrue();
    }

    private static Map<String,Object> respond(ChildAgent.Result result) {
        var state = new LinkedHashMap<>(result.waiting());
        var question = (Map<?,?>) state.get("pendingQuestion");
        state.put("interruptionId",question.get("interruptionId"));
        state.put("toolCallId",question.get("toolCallId"));
        state.put("userReply","用户原文");
        return state;
    }

    private static AssistantMessage.ToolCall question(String id) { return call(id,"ask_user","{\"question\":\"哪周？\"}"); }
    private static AssistantMessage.ToolCall call(String id,String name,String args) {
        return new AssistantMessage.ToolCall(id,"function",name,args);
    }
    private static AssistantMessage batch(AssistantMessage.ToolCall... calls) {
        return AssistantMessage.builder().toolCalls(List.of(calls)).content("").build();
    }
    private static ToolCallback tool(String name,AtomicInteger count) {
        var definition = ToolDefinition.builder().name(name).description(name).inputSchema("{\"type\":\"object\"}").build();
        return new ToolCallback() {
            public ToolDefinition getToolDefinition() { return definition; }
            public String call(String input) { count.incrementAndGet(); return "ok"; }
        };
    }
}
