package com.dataagent.runtime.workflow;

import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.model.workflow.WorkflowSnapshot;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.*;

class WorkflowDriverTest {
    @Test
    void routesOnlyAfterCompletionAndResumesTheSameVisit() {
        List<String> seen = new ArrayList<>();
        WorkflowGraph graph = new WorkflowGraph("test", 1, "验证节点执行与恢复");
        graph.addNode("spec", ctx -> {
            seen.add("spec");
            ctx.data().put("requirement", "refund");
        });
        graph.addNode("review", ctx -> {
            seen.add((String) ctx.toolContext().get("run"));
            assertThat(ctx.data().get("requirement")).isEqualTo("refund");
            WorkflowSnapshot.Answer answer = ctx.askHuman("review", new PendingQuestion("q", "t", "OK?", List.of()));
            ctx.data().put("decision", answer.text());
        });
        graph.addEdge(WorkflowGraph.START, "spec");
        graph.addEdge("spec", "review");
        graph.addConditionEdge("review", ctx -> "revise".equals(ctx.data().get("decision")) ? "spec" : WorkflowGraph.END);
        WorkflowDriver driver = new WorkflowDriver(graph);
        WorkflowSnapshot first = graph.start(Map.of());
        WorkflowSnapshot review = driver.step(first, Map.of(), null);
        WorkflowSnapshot waiting = driver.step(review, Map.of("run", "first-review"), null);
        assertThat(waiting.data()).doesNotContainKey("run");
        assertThat(waiting.visitId()).isEqualTo(review.visitId());
        assertThat(waiting.pending().key()).isEqualTo("review");
        WorkflowSnapshot again = driver.step(waiting.withAnswer(new WorkflowSnapshot.Answer(
                new QuestionReply("q","t"), "revise", "now")), Map.of("run", "resumed-review"), null);
        assertThat(again.node()).isEqualTo("spec");
        assertThat(again.visitId()).isNotEqualTo(first.visitId());
        driver.step(again, Map.of(), null);
        assertThat(seen).containsExactly("spec","first-review","resumed-review","spec");
        assertThat(graph.start(Map.of()).data()).isEmpty();
        assertThat(first.data()).isEmpty();
        assertThatThrownBy(() -> new WorkflowDriver(new WorkflowGraph("test", 2, "验证版本匹配")).step(first, Map.of(), null))
                .isInstanceOf(IllegalStateException.class);
    }
}
