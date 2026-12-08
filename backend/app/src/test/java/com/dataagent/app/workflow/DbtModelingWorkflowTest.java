package com.dataagent.app.workflow;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

import com.alibaba.fastjson2.JSON;
import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.git.GitChangeSet;
import com.dataagent.model.git.GitChangeSetRepository;
import com.dataagent.tool.git.GitCommitTool;
import com.dataagent.tool.git.GitDiffTool;
import com.dataagent.tool.git.GitToolContext;
import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.runtime.persistence.Saver;
import org.springframework.ai.chat.model.ChatModel;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.QuestionReply;
import com.dataagent.model.workflow.WorkflowSnapshot;
import com.dataagent.runtime.workflow.NodeContext;
import com.dataagent.runtime.workflow.WorkflowDriver;
import com.dataagent.runtime.workflow.WorkflowGraph;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class DbtModelingWorkflowTest {
    private final UUID user = UUID.randomUUID();
    private final Map<String, Object> turn = GitToolContext.forTurn(new AccountToolContext(user, "team/dbt", "", 0, null), "session");
    private final GitDiffTool diff = mock(GitDiffTool.class);
    private final GitCommitTool commit = mock(GitCommitTool.class);
    private final GitChangeSetRepository changes = mock(GitChangeSetRepository.class);
    private final GitChangeSet draft = new GitChangeSet();
    private final WorkflowGraph graph = new DbtModelingWorkflow(changes, diff, commit).build(
            () -> new ReactAgent.Builder().model(mock(ChatModel.class)).saver(mock(Saver.class)));
    private final WorkflowDriver driver = new WorkflowDriver(graph);
    private final Function<ReactAgent, NodeContext.ReactRunner> runner = agent -> (frame, pending, answer, input, instructions, tools) -> {
        assertThat(tools).doesNotContain("git_commit", "startWorkFlow");
        if ("spec-analyst".equals(frame.agentName())) assertThat(tools).containsExactly("ask_user");
        if ("planner".equals(frame.agentName())) assertThat(tools).doesNotContain("git_edit");
        return new NodeContext.ReactResult(input, null, null);
    };

    private WorkflowSnapshot reachReview(List<Map<String, Object>> files) {
        when(changes.find(user, "session")).thenReturn(Optional.of(draft));
        when(diff.call(eq("{}"), any())).thenReturn(JSON.toJSONString(Map.of("diffs", files, "branch", "main",
                "repository", "team/dbt", "baseCommitSha", "base")));
        WorkflowSnapshot next = graph.start(Map.of("request", "按门店和天统计退款金额"));
        for (String node : List.of("spec", "plan", "draft", "review")) {
            assertThat(next.node()).isEqualTo(node);
            next = driver.step(next, turn, runner);
        }
        return next;
    }

    private WorkflowSnapshot reply(WorkflowSnapshot state, String action) {
        PendingQuestion q = state.pending().question();
        return driver.step(state.withAnswer(new WorkflowSnapshot.Answer(
                new QuestionReply(q.interruptionId(), q.toolCallId(), action), "用户意见", "now")), turn, runner);
    }

    @Test void scopeChangeRestartsSpecAndKeepsDraftWhereasRevisionGoesStraightToDeveloper() {
        WorkflowSnapshot review = reachReview(List.of(Map.of("operation", "create", "path", "refund.sql", "diff", "new model")));
        assertThat(review.pending().question().actions()).contains("commit");
        WorkflowSnapshot newSpec = reply(review, "changeSpec");
        assertThat(newSpec.node()).isEqualTo("spec");
        WorkflowSnapshot newPlan = driver.step(newSpec, turn, runner);
        assertThat(newPlan.node()).isEqualTo("plan");
        assertThat(newPlan.data()).containsKey("draftSummary").doesNotContainKey("feedback");
        assertThat(newPlan.data().get("spec").toString()).contains("用户意见");
        assertThat(reply(review, "revise").node()).isEqualTo("draft");
    }

    @Test void emptyDraftShowsTargetAndCanFinishWithoutCommitting() {
        WorkflowSnapshot review = reachReview(List.of());
        assertThat(review.pending().question().question()).contains("本次改动为空", "main");
        assertThat(review.pending().question().actions()).doesNotContain("commit");
        assertThat(reply(review, "keepDraft").node()).isEqualTo(WorkflowGraph.END);
        verifyNoInteractions(commit);
    }

    @Test void reviewIncludesFullContentsWhenTheToolTruncatesTheDiff() {
        draft.getFiles().put("model.sql", new GitChangeSet.FileChange("base", "all original rows", "all updated rows"));
        WorkflowSnapshot review = reachReview(List.of(Map.of("path", "model.sql", "diff", "short preview", "truncated", true)));
        assertThat(review.pending().question().question()).contains("short preview", "all original rows", "all updated rows");
    }

    @Test void lookupCannotCommitANewDraftOrResolveAnotherSubmission() {
        draft.setId("original");
        WorkflowSnapshot review = reachReview(List.of(Map.of("path", "model.sql", "diff", "new model")));
        WorkflowSnapshot approved = reply(review, "commit");
        when(commit.call(anyString(), any())).thenReturn(JSON.toJSONString(Map.of("status", "UNKNOWN")));
        WorkflowSnapshot lookup = driver.step(approved, turn, runner);
        assertThat(lookup.pending().kind()).isEqualTo(WorkflowSnapshot.WaitKind.COMMIT_LOOKUP);
        assertThat(reply(lookup, "lookupCommit").pending()).isNotNull();
        draft.setId("other");
        draft.setStatus(GitChangeSet.Status.SUBMITTING);
        assertThat(reply(lookup, "lookupCommit").pending()).isNotNull();
        verify(commit, times(1)).call(anyString(), any());
    }

    @Test void commitReportsFilesReturnedByGit() {
        WorkflowSnapshot review = reachReview(List.of(Map.of("operation", "create", "path", "refund.sql", "diff", "v1")));
        draft.setId("c1");
        WorkflowSnapshot approved = reply(review, "commit");
        when(commit.call(anyString(), any())).thenReturn(JSON.toJSONString(Map.of("status", "COMMITTED", "repository", "team/dbt",
                "branch", "main", "files", List.of(Map.of("path", "current.sql")), "committedSha", "sha", "commitUrl", "url")));
        WorkflowSnapshot updated = driver.step(approved, turn, runner);
        assertThat(updated.node()).isEqualTo(WorkflowGraph.END);
        assertThat(updated.data().get("result").toString()).contains("current.sql");
    }
}
