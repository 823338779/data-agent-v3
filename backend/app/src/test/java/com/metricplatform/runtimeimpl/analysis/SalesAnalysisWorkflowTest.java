package com.metricplatform.runtimeimpl.analysis;

import com.metricplatform.runtimeimpl.workflow.ChatWorkflow;
import java.time.Instant;
import com.metricplatform.runtimeimpl.workflow.StateGraph;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class SalesAnalysisWorkflowTest {
    private final AtomicInteger reads = new AtomicInteger();
    private final SalesEvidenceSource source = new SalesEvidenceSource() {
        public Map<String, String> definitions(UUID userId) { return Map.of("net_sales", "支付减成功退款"); }
        public List<Row> query(UUID userId, Query query) {
            reads.incrementAndGet();
            assertThat(query.targetStart()).hasToString("2026-11-23");
            assertThat(query.comparisonEnd()).hasToString("2026-11-22");
            if (query.path().isEmpty()) return List.of(new Row("华东", "70", "100", "门店", "test/region"),
                    new Row("华南", "55", "50", "", "test/region"));
            assertThat(query.path()).containsExactly("华东");
            return List.of(new Row("门店A", "70", "100", "", "test/store"));
        }
    };
    private static final Instant SUNDAY = Instant.parse("2026-12-06T08:00:00Z");
    private final SalesAnalysisWorkflow flow = new SalesAnalysisWorkflow(source);
    private final UUID user = UUID.randomUUID();

    @Test
    void refusalLeavesOrdinaryChatAndAcceptanceStartsAnalyze() {
        var invited = legacyInvitation("分析销售额");
        assertThat(turn(flow, invited, "会查什么", SUNDAY, feedback("{\"answer\":\"比较两期\"}")).checkpoint())
                .containsEntry("nextNode", "consent").doesNotContainKey("analysisId");
        assertThat(turn(flow, invited, "拒绝", SUNDAY, feedback("{\"decision\":\"decline\"}")).checkpoint()).isEmpty();
        var waiting = start(flow);
        assertThat(waiting.checkpoint()).containsEntry("nextNode","analyze").containsKey("analysisId");
        var cancelled = turn(flow, waiting,"退出分析", SUNDAY, complete("{\"decision\":\"EXIT\"}"));
        assertThat(cancelled.checkpoint()).containsEntry("status","CANCELLED").containsEntry("nextNode","__end__")
                .doesNotContainKeys("child","childRef","pendingQuestion");
        assertThat(reads).hasValue(0);
    }

    @Test
    void requestionsRetainTheChildAndDrilldownCanExitSummarizeOrQuery() {
        var waiting = start(flow);
        var again = turn(flow, waiting, "怎么算？", SUNDAY, ask("支付减成功退款。和哪个周期比？"));
        assertThat(again.text()).contains("支付减成功退款");
        assertThat(child(again).get("childThreadId")).isEqualTo(child(waiting).get("childThreadId"));
        assertThat(child(again).get("childCheckpointId")).isNotEqualTo(child(waiting).get("childCheckpointId"));
        assertThat(reads).hasValue(0);
        var found = turn(flow, again, "前一周", SUNDAY, complete("""
                {"decision":"QUERY","comparison":"preceding_week"}
                """), ask("要继续下钻吗？"));
        assertThat(found.checkpoint()).containsEntry("nextNode","drilldown");
        assertThat(found.text()).contains("150","125","华东");
        assertThat(child(found).get("childThreadId")).isNotEqualTo(child(again).get("childThreadId"));
        assertThat(reads).hasValue(1);
        var cancelled = turn(flow,found,"退出分析",SUNDAY,complete("{\"decision\":\"EXIT\"}"));
        assertThat(cancelled.checkpoint()).containsEntry("status","CANCELLED");
        var done = turn(flow,found,"直接总结",SUNDAY,complete("{\"decision\":\"SUMMARIZE\"}"));
        assertThat(done.checkpoint()).containsEntry("status","COMPLETED").doesNotContainKeys("child","pendingQuestion");
        assertThat(done.text()).contains("150","125","test/region","支付减成功退款");
        assertThat(reads).hasValue(1);
        var store = turn(flow,found,"查华东",SUNDAY,complete("{\"decision\":\"QUERY\",\"group\":\"华东\"}"));
        assertThat(store.text()).contains("test/store","test/region");
        assertThat(reads).hasValue(2);
    }

    @Test
    void acceptsAReplyToAPreviousVersionWithoutInventingAnAskUserCall() {
        for (String legacy : List.of("clarify", "chooseDrilldown")) {
            var saved = new StateGraph.Checkpoint(legacy, Map.of("analysisId", "previous",
                    "userReply", "退出分析", "receivedAt", SUNDAY.toString(), "askedOn", "2026-12-06"));
            var result = flow.resume(saved, user, List.of(new UserMessage("退出分析")), (messages, tools) -> {
                assertThat(messages.stream().filter(UserMessage.class::isInstance)
                        .map(message -> message.getText())).containsExactly("退出分析");
                return complete("{\"decision\":\"EXIT\"}");
            });
            assertThat(result.checkpoint()).containsEntry("analysisId", "previous")
                    .containsEntry("nextNode", StateGraph.END).containsEntry("status", "CANCELLED");
        }
    }

    @Test
    void persistsPeriodConfirmedInAnIntermediateReplyAcrossTheWeekBoundary() {
        var monday = Instant.parse("2026-12-07T03:00:00Z");
        var invitation = legacyInvitation("请分析销售");
        var waiting = turn(flow, invitation, "同意", SUNDAY, feedback("{\"decision\":\"accept\"}"), ask("目标期？"));
        var partial = turn(flow, waiting, "查上周的净销售额", SUNDAY, call("ask_user", """
                {"question":"和哪周比？","metric":"net_sales","period":"last_week"}
                """));
        assertThat(partial.checkpoint()).containsEntry("targetStart", "2026-11-23");
        var found = turn(flow, partial, "和前一周比", monday, complete("""
                {"decision":"QUERY","comparison":"preceding_week"}
                """), ask("继续下钻？"));
        assertThat(found.checkpoint()).containsEntry("nextNode", "drilldown");
        assertThat(reads).hasValue(1);
    }

    @Test
    void relativeWeekUsesTheDateOfTheQuestionAndExplicitComparisonOverridesPreviousWeek() {
        var offline = new SalesAnalysisWorkflow(null);
        var invitation = legacyInvitation("上周销售额");
        var monday = Instant.parse("2026-12-07T03:00:00Z");
        for (String period : List.of("last_week","original_last_week")) {
            var result = turn(offline, invitation, "同意", monday,
                    feedback("{\"decision\":\"accept\",\"metric\":\"net_sales\",\"comparison\":\"preceding_week\",\"period\":\""+period+"\"}"),
                    complete("{\"decision\":\"QUERY\",\"comparisonStart\":\"2026-10-01\",\"comparisonEnd\":\"2026-10-31\"}"));
            assertThat(result.text()).contains("尚未接入销售数据源","2026-10-31",
                    period.equals("last_week") ? "2026-11-30" : "2026-11-23");
        }
    }

    private static ChatWorkflow.Reply legacyInvitation(String question) {
        return new ChatWorkflow.Reply("历史邀请", Map.of("flow", "sales-analysis", "nextNode", "consent",
                "originalQuestion", question, "askedOn", "2026-12-06"));
    }

    private ChatWorkflow.Reply start(SalesAnalysisWorkflow workflow) {
        return turn(workflow,legacyInvitation("上周销售额为什么下降？"),"同意按净销售额",SUNDAY,
                feedback("{\"decision\":\"accept\",\"metric\":\"net_sales\",\"period\":\"original_last_week\"}"),ask("和哪个周期比？"));
    }

    private static Map<?,?> child(ChatWorkflow.Reply reply) {
        return (Map<?,?>) reply.checkpoint().get("child");
    }

    private static AssistantMessage call(String tool,String arguments) {
        return AssistantMessage.builder().content("").toolCalls(List.of(
                new AssistantMessage.ToolCall("K7","function",tool,arguments))).build();
    }
    private static AssistantMessage ask(String question) { return call("ask_user","{\"question\":\""+question+"\"}"); }
    private static AssistantMessage complete(String args) { return call("complete_sales_node",args); }
    private static AssistantMessage feedback(String args) { return call("sales_analysis_consent",args); }

    private ChatWorkflow.Reply turn(SalesAnalysisWorkflow workflow, ChatWorkflow.Reply prior,String answer,Instant time,AssistantMessage... responses) {
        var input = new java.util.HashMap<String,Object>(Map.of("receivedAt",time.toString(),"userReply",answer));
        if (prior.checkpoint().get("pendingQuestion") instanceof Map<?,?> pending) {
            input.put("interruptionId",pending.get("interruptionId"));
            input.put("toolCallId",pending.get("toolCallId"));
        }
        var script = new java.util.ArrayDeque<>(List.of(responses));
        var checkpoint = StateGraph.Checkpoint.restore(prior.checkpoint()).updateState(input);
        var reply = workflow.resume(checkpoint,user,List.of(new UserMessage(answer)),(messages,tools) -> script.remove());
        assertThat(script).isEmpty();
        return reply;
    }
}
