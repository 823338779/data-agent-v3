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
import com.dataagent.tool.git.GitBranchesTool;
import com.dataagent.tool.git.GitListTool;
import com.dataagent.tool.git.GitSearchTool;
import com.dataagent.tool.git.GitReadTool;
import com.dataagent.tool.git.GitBeginEditTool;
import com.dataagent.tool.git.GitEditTool;
import com.dataagent.tool.skills.ReadSkillTool;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.metadata.ToolMetadata;
import com.dataagent.tool.git.GitToolContext;
import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.runtime.persistence.Saver;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import com.dataagent.model.account.AccountIdentity;
import java.util.ArrayList;
import reactor.core.publisher.Flux;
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
    private final GitDiffTool diff = declared(GitDiffTool.class, "git_diff");
    private final GitCommitTool commit = mock(GitCommitTool.class);
    private final GitChangeSetRepository changes = mock(GitChangeSetRepository.class);
    private final GitChangeSet draft = new GitChangeSet();
    private final ChatModel model = mock(ChatModel.class);
    private final WorkflowGraph graph = new DbtModelingWorkflow(changes, diff, commit,
            declared(GitBranchesTool.class, "git_branches"), declared(GitListTool.class, "git_list"),
            declared(GitSearchTool.class, "git_search"), declared(GitReadTool.class, "git_read"),
            declared(GitBeginEditTool.class, "git_begin_edit"), declared(GitEditTool.class, "git_edit"),
            declared(ReadSkillTool.class, "read_skill")).build(
            () -> new ReactAgent.Builder().model(model).saver(mock(Saver.class)).systemPrompt("平台通用规则"));
    private final WorkflowDriver driver = new WorkflowDriver(graph);
    private final Function<ReactAgent, NodeContext.ReactRunner> runner = agent -> (frame, pending, answer, input) ->
            new NodeContext.ReactResult(input, null, null);

    private static <T extends ToolCallback> T declared(Class<T> type, String name) {
        T tool = mock(type);
        when(tool.getToolDefinition()).thenReturn(ToolDefinition.builder().name(name).description(name).inputSchema("{}").build());
        when(tool.getToolMetadata()).thenReturn(ToolMetadata.builder().build());
        return tool;
    }

    @Test
    void eachAgentReceivesItsStageInputAndTools() {
        List<List<String>> names = new ArrayList<>();
        List<String> inputs = new ArrayList<>();
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            assertThat(prompt.getSystemMessage().getText()).isEqualTo("平台通用规则");
            inputs.add(prompt.getUserMessage().getText());
            names.add(((ToolCallingChatOptions) prompt.getOptions()).getToolCallbacks().stream()
                    .map(tool -> tool.getToolDefinition().name()).toList());
            return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("结果" + inputs.size())))));
        });
        WorkflowSnapshot snapshot = graph.start(Map.of("request", "开发模型"));
        for (int index = 0; index < 3; index++) {
            snapshot = driver.step(snapshot, turn, agent -> agent.nodeRunner(new AccountIdentity(user),
                    "session", "run", turn, event -> {}));
        }
        assertThat(snapshot.node()).isEqualTo("review");
        assertThat(snapshot.data()).doesNotContainKey("input");
        assertThat(inputs).satisfiesExactly(
                spec -> assertThat(spec).contains("分析用户想要的 dbt 模型", "原始需求：开发模型\n已分析需求：\n用户变更："),
                plan -> assertThat(plan).contains("制定 dbt 模型开发计划", "需求说明：结果1"),
                draft -> assertThat(draft).contains("依据计划开发 dbt 模型", "开发计划：结果2\n已有草稿：\n修改意见："));
        assertThat(names).containsExactly(List.of("ask_user"),
                List.of("git_branches", "git_list", "git_search", "git_read", "git_diff", "ask_user"),
                List.of("read_skill", "git_list", "git_search", "git_read", "git_begin_edit", "git_edit", "git_diff"));
    }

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
        PendingQuestion q = state.pending();
        return driver.step(state.withAnswer(new WorkflowSnapshot.Answer(
                new QuestionReply(q.interruptionId(), q.toolCallId(), action), "用户意见", "now")), turn, runner);
    }

    @Test void scopeChangeRestartsSpecAndKeepsDraftWhereasRevisionGoesStraightToDeveloper() {
        WorkflowSnapshot review = reachReview(List.of(Map.of("operation", "create", "path", "refund.sql", "diff", "new model")));
        assertThat(review.pending().actions()).contains("commit");
        WorkflowSnapshot newSpec = reply(review, "changeSpec");
        assertThat(newSpec.node()).isEqualTo("spec");
        WorkflowSnapshot newPlan = driver.step(newSpec, turn, runner);
        assertThat(newPlan.node()).isEqualTo("plan");
        assertThat(newPlan.data()).containsKey("draftSummary").doesNotContainKey("feedback");
        assertThat(newPlan.data().get("spec").toString()).contains("用户意见");
        assertThat(reply(review, "revise").node()).isEqualTo("draft");
    }

    @Test void aReplyToAnEarlierReviewVisitIsRejected() {
        WorkflowSnapshot first = reachReview(List.of(Map.of("path", "model.sql", "diff", "new model")));
        WorkflowSnapshot draftAgain = reply(first, "revise");
        WorkflowSnapshot second = driver.step(driver.step(draftAgain, turn, runner), turn, runner);
        assertThat(second.visitId()).isNotEqualTo(first.visitId());
        PendingQuestion old = first.pending();
        WorkflowSnapshot.Answer stale = new WorkflowSnapshot.Answer(
                new QuestionReply(old.interruptionId(), old.toolCallId(), "commit"), "旧答复", "now");
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> driver.step(second.withAnswer(stale), turn, runner))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("待答问题");
        verifyNoInteractions(commit);
    }

    @Test void emptyDraftShowsTargetAndCanFinishWithoutCommitting() {
        WorkflowSnapshot review = reachReview(List.of());
        assertThat(review.pending().question()).contains("本次改动为空", "main");
        assertThat(review.pending().actions()).doesNotContain("commit");
        assertThat(reply(review, "keepDraft").node()).isEqualTo(WorkflowGraph.END);
        verifyNoInteractions(commit);
    }

    @Test void reviewIncludesFullContentsWhenTheToolTruncatesTheDiff() {
        draft.getFiles().put("model.sql", new GitChangeSet.FileChange("base", "all original rows", "all updated rows"));
        WorkflowSnapshot review = reachReview(List.of(Map.of("path", "model.sql", "diff", "short preview", "truncated", true)));
        assertThat(review.pending().question()).contains("short preview", "all original rows", "all updated rows");
    }

    @Test void lookupCannotCommitANewDraftOrResolveAnotherSubmission() {
        draft.setId("original");
        WorkflowSnapshot review = reachReview(List.of(Map.of("path", "model.sql", "diff", "new model")));
        WorkflowSnapshot approved = reply(review, "commit");
        when(commit.call(anyString(), any())).thenReturn(JSON.toJSONString(Map.of("status", "UNKNOWN")));
        WorkflowSnapshot lookup = driver.step(approved, turn, runner);
        assertThat(lookup.pending().actions()).containsExactly("lookupCommit");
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
