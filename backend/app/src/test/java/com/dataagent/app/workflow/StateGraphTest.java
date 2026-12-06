package com.dataagent.app.workflow;

import com.dataagent.runtime.workflow.StateGraph;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;

class StateGraphTest {
    @Test
    void interruptsBeforeFeedbackAndResumesExactlyOncePerReply() {
        var calls = new java.util.ArrayList<String>();
        var graph = new StateGraph()
                .addNode("prepare", state -> { calls.add("prepare"); return Map.of("metric", "net_sales"); })
                .addNode("clarify", state -> { calls.add((String) state.get("feedback")); return Map.of(); })
                .addEdge("prepare", "clarify")
                .addConditionalEdges("clarify", state -> state.get("feedback").equals("上周同期") ? "done" : "wait",
                        Map.of("done", StateGraph.END, "wait", "clarify"))
                .compile("prepare", "clarify");
        var first = graph.invoke(Map.of());
        assertThat(first.nextNode()).isEqualTo("clarify");
        var second = graph.resume(first.updateState(Map.of("feedback", "口径是什么？")));
        assertThat(second.nextNode()).isEqualTo("clarify");
        assertThat(first.state()).doesNotContainKey("feedback");
        var last = graph.resume(second.updateState(Map.of("feedback", "上周同期")));
        assertThat(last.nextNode()).isEqualTo(StateGraph.END);
        assertThat(last.state()).containsEntry("metric", "net_sales");
        assertThat(calls).isEqualTo(List.of("prepare", "口径是什么？", "上周同期"));
    }
}
