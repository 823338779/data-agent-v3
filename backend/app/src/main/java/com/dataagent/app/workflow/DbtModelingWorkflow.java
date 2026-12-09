package com.dataagent.app.workflow;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.agent.ToolCallRequestContext;
import com.dataagent.model.git.GitChangeSet;
import com.dataagent.model.git.GitChangeSetRepository;
import com.dataagent.tool.git.GitCommitTool;
import com.dataagent.tool.git.GitBranchesTool;
import com.dataagent.tool.git.GitListTool;
import com.dataagent.tool.git.GitSearchTool;
import com.dataagent.tool.git.GitReadTool;
import com.dataagent.tool.git.GitBeginEditTool;
import com.dataagent.tool.git.GitEditTool;
import com.dataagent.tool.skills.ReadSkillTool;
import com.dataagent.tool.chat.AskUserTool;
import com.dataagent.tool.git.GitDiffTool;
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.workflow.WorkflowSnapshot.Answer;
import com.dataagent.model.workflow.WorkflowSnapshot.WaitKind;
import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.runtime.workflow.AbstractWorkflowGraph;
import com.dataagent.runtime.workflow.NodeContext;
import com.dataagent.runtime.workflow.WorkflowGraph;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.execution.ToolExecutionException;
import org.springframework.stereotype.Component;

/** 一个账号会话内的 dbt 开发图。工具上下文来自当前 Run，只有业务结果进入快照。 */
@Component
public final class DbtModelingWorkflow extends AbstractWorkflowGraph {
    public static final String NAME = "dbt-modeling";
    public static final int VERSION = 1;
    private final GitChangeSetRepository changes;
    private final GitDiffTool diffTool;
    private final GitCommitTool commitTool;
    private final GitBranchesTool branchesTool;
    private final GitListTool listTool;
    private final GitSearchTool searchTool;
    private final GitReadTool readTool;
    private final GitBeginEditTool beginEditTool;
    private final GitEditTool editTool;
    private final ReadSkillTool readSkillTool;

    public DbtModelingWorkflow(GitChangeSetRepository changes, GitDiffTool diffTool, GitCommitTool commitTool,
            GitBranchesTool branchesTool, GitListTool listTool, GitSearchTool searchTool, GitReadTool readTool,
            GitBeginEditTool beginEditTool, GitEditTool editTool, ReadSkillTool readSkillTool) {
        super(NAME, VERSION,
                "当用户要在仓库中新建或修改 dbt 模型、模型 YAML 或数据测试时使用。支持拟定计划、开发草稿、审阅和提交。一次性指标查询留在普通对话中。");
        this.changes = changes;
        this.diffTool = diffTool;
        this.commitTool = commitTool;
        this.branchesTool = branchesTool;
        this.listTool = listTool;
        this.searchTool = searchTool;
        this.readTool = readTool;
        this.beginEditTool = beginEditTool;
        this.editTool = editTool;
        this.readSkillTool = readSkillTool;
    }

    @Override
    protected void configure(WorkflowGraph graph, Supplier<ReactAgent.Builder> agents) {
        ReactAgent specAnalyst = agents.get().name("spec-analyst").systemPrompt("""
                    分析用户想要的 dbt 模型，保留已确认要求。需求足以规划时直接给出需求说明。
                    不设必填项；需要用户决定时调用 ask_user。仓库可核实的口径交给规划阶段。
                    """).tools(new AskUserTool()).build();
        ReactAgent planner = agents.get().name("planner").systemPrompt("""
                    制定 dbt 模型开发计划。结合目标分支、现有修改集和仓库上游核实字段及口径。
                    需要确定分支或仓库无法消除业务歧义时，用 ask_user 举具体例子提问。
                    计划写明目标分支、来源、粒度、日期及金额口径、文件与测试。
                    """).tools(branchesTool, listTool, searchTool, readTool, diffTool, new AskUserTool()).build();
        ReactAgent developer = agents.get().name("developer").systemPrompt("""
                    依据计划开发 dbt 模型。阅读 dbt-model-development 技能及仓库已有模式。
                    使用 git_begin_edit 和 git_edit 在同一修改集中维护 SQL、YAML 和数据测试。
                    保留无关改动；按用户返工意见修订。用 git_diff 核实实际文件并报告文件路径、
                    粒度、口径及测试覆盖。明确说明测试实际运行情况。零改动时列出核对过的分支和文件。
                    """).tools(readSkillTool, listTool, searchTool, readTool, beginEditTool, editTool, diffTool).build();
        graph.addNode("spec", state -> {
            Map<String, Object> data = state.data();
            data.put("input", "原始需求：" + data.get("request") + "\n已分析需求：" + data.getOrDefault("spec", "")
                    + "\n用户变更：" + data.getOrDefault("feedback", ""));
            specAnalyst.asNode().accept(state);
            data.put("spec", data.get("output"));
            data.remove("feedback");
        });
        graph.addNode("plan", state -> {
            state.data().put("input", state.data().get("spec"));
            planner.asNode().accept(state);
            state.data().put("plan", state.data().get("output"));
        });
        graph.addNode("draft", state -> {
            Map<String, Object> data = state.data();
            data.put("input", data.get("plan") + "\n已有草稿：" + data.getOrDefault("draftSummary", "")
                    + "\n修改意见：" + data.getOrDefault("feedback", ""));
            developer.asNode().accept(state);
            data.put("draftSummary", data.get("output"));
            data.remove("feedback");
            data.remove("reviewAction");
        });
        graph.addNode("review", this::review);
        graph.addNode("commit", this::commit);
        graph.addEdge(WorkflowGraph.START, "spec");
        graph.addEdge("spec", "plan");
        graph.addEdge("plan", "draft");
        graph.addEdge("draft", "review");
        graph.addConditionEdge("review", ctx -> switch ((String) ctx.data().get("reviewAction")) {
            case "commit" -> "commit";
            case "revise" -> "draft";
            case "changeSpec" -> "spec";
            case "keepDraft" -> WorkflowGraph.END;
            default -> throw new IllegalArgumentException("未知的审阅动作");
        });
        graph.addEdge("commit", WorkflowGraph.END);
    }

    private void review(NodeContext ctx) {
        Map<String, Object> turn = ctx.toolContext();
        Map<String, Object> data = ctx.data();
        PendingQuestion question;
        if (ctx.pending() == null) {
            Map<String, Object> captured = reviewDiff(turn);
            boolean hasChanges = !((List<?>) captured.get("diffs")).isEmpty();
            question = question(reviewText(data, captured), "review", hasChanges
                    ? List.of("commit", "keepDraft", "revise", "changeSpec")
                    : List.of("keepDraft", "revise", "changeSpec"));
        } else {
            question = ctx.pending().question();
        }
        Answer reply = ctx.askHuman("review-draft", question);
        String action = reply.feedback().action();
        data.put("reviewAction", action);
        switch (action) {
            case "commit" -> data.put("approval", Map.of("changeSetId", currentDraft(turn).map(GitChangeSet::getId).orElse("")));
            case "revise", "changeSpec" -> data.put("feedback", reply.text());
            case "keepDraft" -> {
                String note;
                if (!question.actions().contains("commit")) note = "已结束审阅，本次改动为空。";
                else if (currentDraft(turn).isPresent()) note = "已保留草稿。";
                else note = "本次未提交，当前会话没有待提交的草稿。";
                data.put("result", note + "\n\n" + question.question());
            }
            default -> throw new IllegalArgumentException("未知的审阅动作");
        }
    }

    @SuppressWarnings("unchecked")
    private void commit(NodeContext ctx) {
        Map<String, Object> turn = ctx.toolContext();
        Map<String, Object> data = ctx.data();
        Map<String, Object> approved = (Map<String, Object>) data.get("approval");
        String id = (String) approved.get("changeSetId");
        Map<String, Object> result;
        if (ctx.pending() != null && ctx.pending().kind() == WaitKind.COMMIT_LOOKUP) {
            ctx.askHuman(WaitKind.COMMIT_LOOKUP, id, ctx.pending().question());
            result = lookupCommit(turn, id);
        } else if (id.isEmpty()) {
            result = Map.of("status", "REJECTED", "message", "当前会话没有待提交的草稿。");
        } else {
            result = submitDraft(turn, "dbt: " + firstLine((String) data.get("spec")));
        }
        if ("UNKNOWN".equals(result.get("status"))) {
            ctx.askHuman(WaitKind.COMMIT_LOOKUP, id, question("提交结果待核实。可查询原修改集的提交结果。",
                    "lookup", List.of("lookupCommit")));
        }
        data.remove("approval");
        switch ((String) result.get("status")) {
            case "COMMITTED" -> data.put("result", "已提交到 " + result.get("repository") + " 的 "
                    + result.get("branch") + " 分支。\n\n" + result.get("committedSha") + "\n"
                    + result.get("commitUrl") + "\n\n已提交文件：" + ((List<?>) result.get("files")).stream()
                        .map(file -> ((Map<?, ?>) file).get("path")).toList()
                    + "\n\n" + data.get("draftSummary") + "\n\n本工作流未执行 dbt build。");
            case "REJECTED" -> data.put("result", "本次提交未完成：" + result.get("message"));
            default -> throw new IllegalStateException("未识别的提交结果");
        }
    }

    private Optional<GitChangeSet> currentChangeSet(Map<String, Object> turn) {
        AccountToolContext account = (AccountToolContext) turn.get(AccountToolContext.KEY);
        return changes.find(account.userId(), (String) turn.get(ToolCallRequestContext.SESSION_ID));
    }

    private Optional<GitChangeSet> currentDraft(Map<String, Object> turn) {
        return currentChangeSet(turn).filter(change -> change.getStatus() == GitChangeSet.Status.DRAFT);
    }

    private Map<String, Object> reviewDiff(Map<String, Object> turn) {
        Optional<GitChangeSet> draft = currentDraft(turn);
        if (draft.isEmpty()) return Map.of("diffs", List.of());
        JSONObject result = JSON.parseObject(diffTool.call("{}", new ToolContext(turn)));
        // git_diff 限制单文件返回长度，审阅时同时提供该文件的完整前后内容。
        for (JSONObject file : result.getList("diffs", JSONObject.class)) {
            if (file.getBooleanValue("truncated")) {
                GitChangeSet.FileChange change = draft.get().getFiles().get(file.getString("path"));
                file.put("diff", file.getString("diff") + "\n\n完整原文：\n" + Objects.toString(change.originalContent(), "")
                        + "\n\n完整新内容：\n" + Objects.toString(change.currentContent(), ""));
            }
        }
        return result;
    }

    private Map<String, Object> submitDraft(Map<String, Object> turn, String message) {
        try {
            return callCommit(turn, message);
        } catch (RuntimeException failure) {
            if (currentChangeSet(turn).filter(change -> change.getStatus() == GitChangeSet.Status.SUBMITTING).isPresent()) {
                return Map.of("status", "UNKNOWN");
            }
            if (failure instanceof ToolExecutionException error) {
                return Map.of("status", "REJECTED", "message", JSON.parseObject(error.getCause().getMessage()).getString("message"));
            }
            throw failure;
        }
    }

    private Map<String, Object> lookupCommit(Map<String, Object> turn, String changeSetId) {
        // 只有原修改集处于已发送状态时，git_commit 才具有只读查询语义。
        if (currentChangeSet(turn).filter(change -> change.getId().equals(changeSetId)
                && change.getStatus() != GitChangeSet.Status.DRAFT).isEmpty()) return Map.of("status", "UNKNOWN");
        try {
            return callCommit(turn, "");
        } catch (RuntimeException unavailable) {
            return Map.of("status", "UNKNOWN");
        }
    }

    private JSONObject callCommit(Map<String, Object> turn, String message) {
        return JSON.parseObject(commitTool.call(JSON.toJSONString(Map.of("message", message)), new ToolContext(turn)));
    }

    private static String firstLine(String text) {
        String line = text.strip().lines().findFirst().orElse("更新模型");
        return line.substring(0, Math.min(line.length(), 100));
    }

    private static PendingQuestion question(String text, String kind, List<String> actions) {
        return new PendingQuestion(UUID.randomUUID().toString(), UUID.randomUUID().toString(),
                text, List.of(), kind, actions);
    }

    private static String reviewText(Map<String, Object> data, Map<String, Object> draft) {
        StringBuilder text = new StringBuilder("请审阅本次 dbt 建模草稿。\n\n")
                .append("**需求**\n\n").append(data.get("spec"))
                .append("\n\n**计划**\n\n").append(data.get("plan"))
                .append("\n\n**草稿与测试**\n\n").append(data.get("draftSummary"))
                .append("\n\n本工作流未执行 dbt build。")
                .append("\n\n**完整修改集**\n\n");
        if (draft.containsKey("repository")) text.append(draft.get("repository")).append(" · ")
                .append(draft.get("branch")).append(" · 基线 ").append(draft.get("baseCommitSha"));
        List<?> files = (List<?>) draft.get("diffs");
        if (files.isEmpty()) text.append(" 本次改动为空。");
        for (Object entry : files) {
            Map<?, ?> file = (Map<?, ?>) entry;
            text.append("\n\n").append(file.get("operation")).append(" ").append(file.get("path")).append("\n\n");
            String diff = String.valueOf(file.get("diff"));
            diff.lines().forEach(line -> text.append("    ").append(line).append('\n'));
        }
        return text.toString();
    }
}
