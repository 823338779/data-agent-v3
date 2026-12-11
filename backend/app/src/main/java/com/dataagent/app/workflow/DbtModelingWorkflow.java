package com.dataagent.app.workflow;

import com.dataagent.model.git.GitFileChange;
import com.dataagent.model.git.GitChangeSetStatus;
import com.dataagent.model.workflow.WorkflowUserAnswer;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Supplier;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.agent.AgentRunContext;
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
import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.runtime.workflow.AbstractWorkflowDefinition;
import com.dataagent.runtime.workflow.WorkflowNodeContext;
import com.dataagent.runtime.workflow.WorkflowGraph;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.execution.ToolExecutionException;
import org.springframework.stereotype.Component;

/** 一个账号会话内的 dbt 开发图。工具上下文来自当前 Run，只有业务结果进入快照。 */
@Component
public final class DbtModelingWorkflow extends AbstractWorkflowDefinition {
    public static final String NAME = "dbt-modeling";
    public static final int VERSION = 1;
    private final GitChangeSetRepository changeSetRepository;
    private final GitDiffTool diffTool;
    private final GitCommitTool commitTool;
    private final GitBranchesTool branchesTool;
    private final GitListTool listTool;
    private final GitSearchTool searchTool;
    private final GitReadTool readTool;
    private final GitBeginEditTool beginEditTool;
    private final GitEditTool editTool;
    private final ReadSkillTool readSkillTool;

    public DbtModelingWorkflow(GitChangeSetRepository changeSetRepository, GitDiffTool diffTool, GitCommitTool commitTool,
            GitBranchesTool branchesTool, GitListTool listTool, GitSearchTool searchTool, GitReadTool readTool,
            GitBeginEditTool beginEditTool, GitEditTool editTool, ReadSkillTool readSkillTool) {
        super(NAME, VERSION,
                "用户要求实际修改仓库时使用：dbt 物理模型（SQL、列声明、数据测试），或 MetricFlow 语义定义（数据集、实体、关系、维度、指标），也支持两者一起改。变更先写草稿，再经审阅确认后提交。无修改的方案讨论、资产查看和指标查询留在普通对话。");
        this.changeSetRepository = changeSetRepository;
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
    protected void configure(WorkflowGraph graph, Supplier<ReactAgent.Builder> agentBuilderFactory) {
        ReactAgent specAnalystAgent = agentBuilderFactory.get()
                .agentName("spec-analyst")
                .instructionTemplate("""
                        分析用户要改的对象，保留已确认要求，区分「仅物理模型」「仅语义定义」「两者都改」。需求足以规划时直接给出需求说明。
                        不设必填项；需要用户决定时调用 ask_user。仓库可核实的口径交给规划阶段。

                        原始需求：{request}
                        已分析需求：{spec}
                        用户变更：{feedback}
                        """)
                .tools(new AskUserTool())
                .build();
        ReactAgent planningAgent = agentBuilderFactory.get()
                .agentName("planner")
                .instructionTemplate("""
                        制定 dbt 开发计划。结合目标分支、现有修改集和仓库上游核实字段及口径，标明物理、语义或两者都改。仅语义变更不修改物理 SQL；缺少必需字段时，不擅自扩大范围。
                        需要确定分支或仓库无法消除业务歧义时，用 ask_user 举具体例子提问。
                        计划写明目标分支、来源、粒度、日期及金额口径、文件与待执行的验证。已有其他分支草稿时先与用户确认处理方式，不提交或丢弃旧草稿来解锁。

                        需求说明：{spec}
                        """)
                .tools(branchesTool, listTool, searchTool, readTool, diffTool, new AskUserTool())
                .build();
        ReactAgent developerAgent = agentBuilderFactory.get()
                .agentName("developer")
                .instructionTemplate("""
                        按计划的变更范围调用 read_skill：物理模型读 dbt-model-development；语义定义读 metricflow-metric-development。
                        两层都改时按物理、语义的顺序，基于同一草稿的实际输出字段维护语义定义。仅改语义时不修改物理 SQL，且保留与需求无关的定义。
                        用 git_begin_edit 和 git_edit 修改草稿，用 git_diff 核对实际文件。若旧草稿绑定另一分支，不继续编辑旧草稿；报告阻塞，不自行提交或丢弃。
                        本节点不能执行 dbt 或查询草稿数据。区分已完成的源码核对、已编写的测试和待运行的验证；列出文件、口径和验收入口。
                        完成后交给审阅节点，不自行提交。零改动时列出核对过的分支和文件。

                        开发计划：{plan}
                        已有草稿：{draftSummary}
                        修改意见：{feedback}
                        """)
                .tools(readSkillTool, listTool, searchTool, readTool, beginEditTool, editTool, diffTool)
                .build();

        graph.addAgentNode("spec", specAnalystAgent, "spec", nodeContext -> nodeContext.businessData().remove("feedback"));
        graph.addAgentNode("plan", planningAgent, "plan");
        graph.addAgentNode("draft", developerAgent, "draftSummary", nodeContext -> {
            Map<String, Object> data = nodeContext.businessData();
            data.remove("feedback");
            data.remove("reviewAction");
        });
        graph.addNode("review", this::review);
        graph.addNode("commit", this::commit);
        graph.addEdge(WorkflowGraph.START, "spec");
        graph.addEdge("spec", "plan");
        graph.addEdge("plan", "draft");
        graph.addEdge("draft", "review");
        graph.addConditionEdge("review", nodeContext -> switch ((String) nodeContext.businessData().get("reviewAction")) {
            case "commit" -> "commit";
            case "revise" -> "draft";
            case "changeSpec" -> "spec";
            case "keepDraft" -> WorkflowGraph.END;
            default -> throw new IllegalArgumentException("未知的审阅动作");
        });
        graph.addEdge("commit", WorkflowGraph.END);
    }

    private void review(WorkflowNodeContext nodeContext) {
        Map<String, Object> toolContextValues = nodeContext.toolContext();
        Map<String, Object> data = nodeContext.businessData();
        PendingQuestion question;
        if (nodeContext.pendingQuestion() == null) {
            Map<String, Object> capturedDiff = reviewDiff(toolContextValues);
            boolean hasChanges = !((List<?>) capturedDiff.get("diffs")).isEmpty();
            question = question(reviewText(data, capturedDiff), "review", hasChanges
                    ? List.of("commit", "keepDraft", "revise", "changeSpec")
                    : List.of("keepDraft", "revise", "changeSpec"));
        } else {
            // 恢复直接消费已审阅的那份问题，不重新取 diff 替换之前的展示内容。
            question = nodeContext.pendingQuestion();
        }
        WorkflowUserAnswer reply = nodeContext.askHuman(question);
        String action = reply.questionReply().selectedAction();
        data.put("reviewAction", action);
        switch (action) {
            case "commit" -> data.put("approval", Map.of("changeSetId", currentDraft(toolContextValues).map(GitChangeSet::getChangeSetId).orElse("")));
            case "revise", "changeSpec" -> data.put("feedback", reply.answerText());
            case "keepDraft" -> {
                String note;
                if (!question.allowedActions().contains("commit")) note = "已结束审阅，本次改动为空。";
                else if (currentDraft(toolContextValues).isPresent()) note = "已保留草稿。";
                else note = "本次未提交，当前会话没有待提交的草稿。";
                data.put("result", note + "\n\n" + question.questionText());
            }
            default -> throw new IllegalArgumentException("未知的审阅动作");
        }
    }

    @SuppressWarnings("unchecked")
    private void commit(WorkflowNodeContext nodeContext) {
        Map<String, Object> toolContextValues = nodeContext.toolContext();
        Map<String, Object> data = nodeContext.businessData();
        Map<String, Object> approved = (Map<String, Object>) data.get("approval");
        String approvedChangeSetId = (String) approved.get("changeSetId");
        Map<String, Object> result;
        if (nodeContext.pendingQuestion() != null) {
            nodeContext.askHuman(nodeContext.pendingQuestion());
            // 提交节点在这里等待的是原提交结果，回复后只查被批准的原修改集。
            result = lookupCommit(toolContextValues, approvedChangeSetId);
        } else if (approvedChangeSetId.isEmpty()) {
            result = Map.of("status", "REJECTED", "message", "当前会话没有待提交的草稿。");
        } else {
            result = submitDraft(toolContextValues, "dbt: " + firstLine((String) data.get("spec")));
        }
        // 结果未确认继续保存待答快照，不把通信失败当成提交未发生。
        if ("UNKNOWN".equals(result.get("status"))) {
            nodeContext.askHuman(question("提交结果待核实。可查询原修改集的提交结果。",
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

    private Optional<GitChangeSet> currentChangeSet(Map<String, Object> toolContextValues) {
        AccountToolContext account = (AccountToolContext) toolContextValues.get(AccountToolContext.TOOL_CONTEXT_KEY);
        return changeSetRepository.find(account.userId(), (String) toolContextValues.get(AgentRunContext.SESSION_ID));
    }

    private Optional<GitChangeSet> currentDraft(Map<String, Object> toolContextValues) {
        return currentChangeSet(toolContextValues).filter(change -> change.getStatus() == GitChangeSetStatus.DRAFT);
    }

    private Map<String, Object> reviewDiff(Map<String, Object> toolContextValues) {
        Optional<GitChangeSet> draft = currentDraft(toolContextValues);
        if (draft.isEmpty()) return Map.of("diffs", List.of());
        JSONObject result = JSON.parseObject(diffTool.call("{}", new ToolContext(toolContextValues)));
        // git_diff 限制单文件返回长度，审阅时同时提供该文件的完整前后内容。
        for (JSONObject file : result.getList("diffs", JSONObject.class)) {
            if (file.getBooleanValue("truncated")) {
                GitFileChange change = draft.get().getFileChangesByPath().get(file.getString("path"));
                file.put("diff", file.getString("diff") + "\n\n完整原文：\n" + Objects.toString(change.originalContent(), "")
                        + "\n\n完整新内容：\n" + Objects.toString(change.currentContent(), ""));
            }
        }
        return result;
    }

    private Map<String, Object> submitDraft(Map<String, Object> toolContextValues, String message) {
        try {
            return callCommit(toolContextValues, message);
        } catch (RuntimeException failure) {
            if (currentChangeSet(toolContextValues).filter(change -> change.getStatus() == GitChangeSetStatus.SUBMITTING).isPresent()) {
                return Map.of("status", "UNKNOWN");
            }
            if (failure instanceof ToolExecutionException error) {
                return Map.of("status", "REJECTED", "message", JSON.parseObject(error.getCause().getMessage()).getString("message"));
            }
            throw failure;
        }
    }

    private Map<String, Object> lookupCommit(Map<String, Object> toolContextValues, String changeSetId) {
        // 只有原修改集处于已发送状态时，git_commit 才具有只读查询语义。
        if (currentChangeSet(toolContextValues).filter(change -> change.getChangeSetId().equals(changeSetId)
                && change.getStatus() != GitChangeSetStatus.DRAFT).isEmpty()) return Map.of("status", "UNKNOWN");
        try {
            return callCommit(toolContextValues, "");
        } catch (RuntimeException unavailable) {
            return Map.of("status", "UNKNOWN");
        }
    }

    private JSONObject callCommit(Map<String, Object> toolContextValues, String message) {
        return JSON.parseObject(commitTool.call(JSON.toJSONString(Map.of("message", message)), new ToolContext(toolContextValues)));
    }

    private static String firstLine(String text) {
        String line = text.strip().lines().findFirst().orElse("更新模型");
        return line.substring(0, Math.min(line.length(), 100));
    }

    private static PendingQuestion question(String text, String kind, List<String> actions) {
        return new PendingQuestion(UUID.randomUUID().toString(),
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
