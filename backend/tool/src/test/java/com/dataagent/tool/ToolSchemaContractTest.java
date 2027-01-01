package com.dataagent.tool;

import com.dataagent.model.chat.AskUserArguments;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.model.tool.AwaitUserInputResult;
import com.dataagent.model.tool.ToolReceiptResult;
import com.dataagent.model.tool.StartWorkflowResult;
import com.dataagent.model.workflow.StartWorkflowArguments;
import java.util.Map;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;

import com.dataagent.model.calculation.CalculateArguments;
import com.dataagent.model.calculation.CalculateResponse;
import com.dataagent.model.git.*;
import com.dataagent.model.knowledge.SearchKnowledgeArguments;
import com.dataagent.model.knowledge.SearchKnowledgeResponse;
import com.dataagent.model.metric.*;
import com.dataagent.model.sandbox.RunPythonArguments;
import com.dataagent.model.sandbox.SandboxResult;
import com.dataagent.model.skills.ReadSkillArguments;
import com.dataagent.model.skills.ReadSkillResponse;
import com.dataagent.model.time.*;
import com.dataagent.tool.chat.AskUserTool;
import com.dataagent.tool.git.*;
import com.dataagent.tool.knowledge.SearchKnowledgeTool;
import com.dataagent.tool.metric.QueryMetricsTool;
import com.dataagent.tool.metric.QuerySqlTool;
import com.dataagent.tool.sandbox.RunPythonTool;
import com.dataagent.tool.skills.FileSystemSkillRegistry;
import com.dataagent.tool.skills.ReadSkillTool;
import com.dataagent.tool.workflow.StartWorkflowTool;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import static org.junit.jupiter.api.Assertions.*;

class ToolSchemaContractTest {
    @Test void odsToolsHaveNoConnectionArguments() throws Exception {
        check(new com.dataagent.tool.ods.OdsQueryTool(null), "ods_query",
                Set.of("sql"), Set.of("sql"));
    }

    @TempDir Path skillsDirectory;
    private final GitChangeSetRepository changeSetRepository = new SchemaGitChangeSetRepository();
    private final GitChangeSetService changeSets = new GitChangeSetService(changeSetRepository,
            new GiteaClient("http://127.0.0.1:1/api/v1"));

    @Test void toolDefinitionsKeepNamesPropertiesAndRequiredFields() throws Exception {
        AbstractTool<CurrentTimeArguments, CurrentTimeResponse> currentTime = new CurrentTimeTool();
        check(currentTime, "current_time", Set.of("zone"), Set.of("zone"));
        AbstractTool<ConvertTimeZoneArguments, ConvertTimeZoneResponse> convertTimeZone = new ConvertTimeZoneTool();
        check(convertTimeZone, "convert_time_zone", Set.of("dateTime", "targetZone"), Set.of("dateTime", "targetZone"));
        AbstractTool<GitCommitArguments, GitChangeSetResponse> gitCommit = new GitCommitTool(changeSets);
        check(gitCommit, "git_commit", Set.of("message"), Set.of("message"));
        AbstractTool<GitDiffArguments, GitDiffResponse> gitDiff = new GitDiffTool(changeSets);
        check(gitDiff, "git_diff", Set.of("path"), Set.of());
        AbstractTool<GitDiscardArguments, GitDiscardResponse> gitDiscard = new GitDiscardTool(changeSets);
        check(gitDiscard, "git_discard", Set.of("path"), Set.of());
        AbstractTool<GitEditArguments, GitChangeSetResponse> gitEdit = new GitEditTool(changeSets);
        check(gitEdit, "git_edit", Set.of("path", "edits"), Set.of("path", "edits"));
        check(new GitCreateTool(changeSets), "git_create", Set.of("path", "content"), Set.of("path", "content"));
        check(new GitDeleteTool(changeSets), "git_delete", Set.of("path"), Set.of("path"));
        AbstractTool<GitListArguments, GitSnapshotResponse<GitListData>> gitList = new GitListTool(changeSets);
        check(gitList, "git_list", Set.of("path", "offset"), Set.of());
        AbstractTool<GitReadArguments, GitSnapshotResponse<GitReadData>> gitRead = new GitReadTool(changeSets);
        check(gitRead, "git_read", Set.of("path", "startLine", "endLine"), Set.of("path"));
        AbstractTool<GitSearchArguments, GitSnapshotResponse<GitSearchData>> gitSearch = new GitSearchTool(changeSets);
        check(gitSearch, "git_search", Set.of("query", "target", "path", "offset"), Set.of("query"));
        AbstractTool<ReadSkillArguments, ReadSkillResponse> readSkill = new ReadSkillTool(new FileSystemSkillRegistry(skillsDirectory));
        check(readSkill, "read_skill", Set.of("skill_name", "reference"), Set.of("skill_name"));
        check(new AskUserTool(), "ask_user", Set.of("question", "options"), Set.of("question"));
        check(new StartWorkflowTool(Map.of("dbt", "建模")), "startWorkFlow", Set.of("workflow", "request"), Set.of("workflow", "request"));
    }

    @Test void nonBlankPatternsAcceptWholeToolArguments() throws Exception {
        ReadSkillTool readSkill = new ReadSkillTool(new FileSystemSkillRegistry(skillsDirectory));
        assertAll(
                () -> checkNonBlank(readSkill, "skill_name", "dbt-asset-discovery"),
                () -> checkNonBlank(new GitCommitTool(changeSets), "message", "更新模型说明"),
                () -> checkNonBlank(new CurrentTimeTool(), "zone", "Asia/Shanghai"),
                () -> checkNonBlank(new ConvertTimeZoneTool(), "targetZone", "Asia/Tokyo"),
                () -> checkNonBlank(new AskUserTool(), "question", " 请确认\n是否继续？ "));
    }

    private static void checkNonBlank(ToolCallback tool, String field, String example) throws Exception {
        JsonNode schema = new ObjectMapper().readTree(tool.getToolDefinition().inputSchema());
        String pattern = schema.path("properties").path(field).path("pattern").asText();
        String name = tool.getToolDefinition().name() + "." + field;
        assertTrue(example.matches(pattern), name + " 应完整匹配 " + example);
        assertFalse(" \t\n".matches(pattern), name + " 不应接受纯空白");
    }

    @Test void contextualToolsKeepTheirArgumentSchemas() throws Exception {
        AbstractTool<SearchKnowledgeArguments, SearchKnowledgeResponse> search = new SearchKnowledgeTool(
                (id, query, kb, limit) -> List.of(), 5);
        check(search, "search_knowledge", Set.of("query", "knowledgeBaseId", "topK"), Set.of("query"));
        AbstractTool<RunPythonArguments, SandboxResult> python = new RunPythonTool((owner, session, script) -> fail());
        check(python, "run_python", Set.of("code"), Set.of("code"));
        String url = "http://127.0.0.1:1";
        AbstractTool<QuerySqlArguments, QuerySqlResponse> sql = new QuerySqlTool(url, id -> fail(), new GiteaClient(url + "/api/v1"));
        check(sql, "query_sql", Set.of("environmentId", "expectedBuildId", "sql", "mode", "limit"), Set.of("environmentId", "sql"));
        AbstractTool<QueryMetricsArguments, QueryMetricsResponse> metrics = new QueryMetricsTool(url, id -> fail());
        check(metrics, "query_metrics", Set.of("environmentId", "expectedBuildId", "metrics", "mode", "groupBy",
                "filters", "startTime", "endTime", "orderBy", "limit"), Set.of("environmentId", "metrics"));
    }

    @Test void pythonAndKnowledgeUseTheirDeclaredArgumentTypes() throws Exception {
        ObjectMapper json = new ObjectMapper();
        RunPythonTool python = new RunPythonTool((owner, session, script) -> fail());
        JsonNode pythonSchema = json.readTree(python.getToolDefinition().inputSchema());
        assertEquals(json.readTree(JsonSchemaGenerator.generateForType(RunPythonArguments.class)), pythonSchema);
        assertTrue("x = 1\nprint(x)\n".matches(pythonSchema.at("/properties/code/pattern").asText()));
        assertEquals(65536, pythonSchema.at("/properties/code/maxLength").asInt());
        assertTrue(pythonSchema.at("/properties/code/description").asText().contains("UTF-8"));

        SearchKnowledgeTool search = new SearchKnowledgeTool((id, query, kb, limit) -> List.of(), 5);
        JsonNode knowledge = json.readTree(search.getToolDefinition().inputSchema());
        assertEquals(json.readTree(JsonSchemaGenerator.generateForType(SearchKnowledgeArguments.class)), knowledge);
        checkNonBlank(search, "query", "销售额 计算口径");
        assertEquals("uuid", knowledge.at("/properties/knowledgeBaseId/format").asText());
        assertEquals(1, knowledge.at("/properties/topK/minimum").asInt());
        assertEquals(10, knowledge.at("/properties/topK/maximum").asInt());
    }

    @Test void startWorkflowEmitsConfirmationQuestionWithTargetWorkflowAndRequest() {
        StartWorkflowTool tool = new StartWorkflowTool(Map.of("dbt", "建模"));
        String input = "{\"workflow\":\"dbt\",\"request\":\"构建退款汇总表\"}";
        ToolCall call = new ToolCall("wf-call-1", "function", StartWorkflowTool.NAME, input);
        AwaitUserInputResult waiting = assertInstanceOf(AwaitUserInputResult.class,
                tool.invoke(call, new ToolContext(Map.of())));
        assertEquals("wf-call-1", waiting.pendingQuestion().toolCallId());
        assertEquals(StartWorkflowTool.QUESTION_KIND, waiting.pendingQuestion().questionKind());
        assertEquals(List.of(StartWorkflowTool.ACTION_CONFIRM, StartWorkflowTool.ACTION_CANCEL),
                waiting.pendingQuestion().allowedActions());
        assertEquals(List.of(), waiting.pendingQuestion().answerOptions());
        assertTrue(waiting.pendingQuestion().questionText().contains("dbt"));
        assertTrue(waiting.pendingQuestion().questionText().contains("建模"));
        assertTrue(waiting.pendingQuestion().questionText().contains("构建退款汇总表"));
        assertEquals(new StartWorkflowResult("dbt", "构建退款汇总表"), tool.resolveConfirmed(input));
        assertThrows(UnsupportedOperationException.class, () -> tool.call(input));
    }

    @Test void questionUsesOnlyTheOriginalCallIdAndDoesNotExposeControlData() {
        AbstractTool<AskUserArguments, AwaitUserInputResult> tool = new AskUserTool();
        ToolContext batch = new ToolContext(Map.of(AgentTool.TOOL_CALL_ID, "old"));
        String input = "{\"question\":\" 确认吗？ \",\"options\":[\"是\"],\"toolCallId\":\"forged\"}";
        for (String id : List.of("first", "second")) {
            ToolCall call = new ToolCall(id, "function", AskUserTool.NAME, input);
            AwaitUserInputResult wait = assertInstanceOf(AwaitUserInputResult.class, tool.invoke(call, batch));
            assertEquals(id, wait.pendingQuestion().toolCallId());
            assertEquals("确认吗？", wait.pendingQuestion().questionText());
            assertEquals(List.of("是"), wait.pendingQuestion().answerOptions());
        }
        assertEquals("old", batch.getContext().get(AgentTool.TOOL_CALL_ID));
        assertThrows(UnsupportedOperationException.class, () -> tool.call(input));
        assertThrows(UnsupportedOperationException.class, () -> tool.call(input, batch));
    }

    @Test void typedQuestionAllowsMissingOptionsAndRejectsBlankText() {
        ToolContext context = new ToolContext(Map.of(AgentTool.TOOL_CALL_ID, "q"));
        AskUserTool tool = new AskUserTool();
        AwaitUserInputResult wait = tool.execute(new AskUserArguments(" 继续吗？ ", null), context);
        assertEquals("继续吗？", wait.pendingQuestion().questionText());
        assertEquals(List.of(), wait.pendingQuestion().answerOptions());
        assertThrows(IllegalArgumentException.class, () -> tool.execute(new AskUserArguments(" ", List.of()), context));
    }

    @Test void typedWorkflowRequiresRegistrationNonBlankRequestAndExactConfirmation() {
        StartWorkflowTool tool = new StartWorkflowTool(Map.of("dbt", "建模"));
        ToolContext context = new ToolContext(Map.of(AgentTool.TOOL_CALL_ID, "wf-1"));
        assertThrows(IllegalArgumentException.class, () -> tool.execute(new StartWorkflowArguments("missing", "建模"), context));
        assertThrows(IllegalArgumentException.class, () -> tool.execute(new StartWorkflowArguments("dbt", " "), context));
        assertThrows(IllegalArgumentException.class, () -> tool.resolveConfirmed("{\"workflow\":\"missing\",\"request\":\"建模\"}"));
        assertTrue(StartWorkflowTool.isConfirmed("确认启动工作流"));
        assertTrue(StartWorkflowTool.isConfirmed(" 确认启动工作流 \n"));
        assertFalse(StartWorkflowTool.isConfirmed("取消启动"));
        assertFalse(StartWorkflowTool.isConfirmed("确认启动工作流，但改成近7天"));
        assertFalse(StartWorkflowTool.isConfirmed(null));
    }

    @Test void runtimeEntryUsesTheSameSerializationAndValidationAsSpringCallbacks() {
        ToolContext context = new ToolContext(Map.of());
        ToolCall conversion = new ToolCall("tz", "function", "convert_time_zone",
                "{\"dateTime\":\"2026-12-02T23:30:00-05:00\",\"targetZone\":\"Asia/Tokyo\"}");
        ConvertTimeZoneTool convertTool = new ConvertTimeZoneTool();
        ToolReceiptResult receipt = assertInstanceOf(ToolReceiptResult.class, convertTool.invoke(conversion, context));
        assertEquals("\"2026-12-03T13:30:00+09:00[Asia/Tokyo]\"", receipt.receipt().toToolResponse().responseData());
        SearchKnowledgeTool knowledge = new SearchKnowledgeTool((id, query, kb, limit) -> fail(), 5);
        ToolCall search = new ToolCall("s", "function", SearchKnowledgeTool.NAME, "not-json");
        ToolReceiptResult missingAccount = assertInstanceOf(ToolReceiptResult.class, knowledge.invoke(search, context));
        assertEquals(knowledge.call(search.arguments(), context), missingAccount.receipt().toToolResponse().responseData());
    }

    private static void check(ToolCallback tool, String name, Set<String> properties, Set<String> required) throws Exception {
        assertEquals(name, tool.getToolDefinition().name());
        JsonNode schema = new ObjectMapper().readTree(tool.getToolDefinition().inputSchema());
        assertTrue(schema.path("additionalProperties").isBoolean() && !schema.path("additionalProperties").booleanValue(), name);
        checkDescriptions(schema, name);
        Set<String> actualProperties = new HashSet<>();
        schema.path("properties").fieldNames().forEachRemaining(actualProperties::add);
        Set<String> actualRequired = new HashSet<>();
        schema.path("required").forEach(field -> actualRequired.add(field.asText()));
        assertEquals(properties, actualProperties, name + " properties");
        assertEquals(required, actualRequired, name + " required");
    }

    private static void checkDescriptions(JsonNode schema, String path) {
        if (schema.isArray()) {
            schema.forEach(item -> checkDescriptions(item, path));
            return;
        }
        if (!schema.isObject()) return;
        if ("object".equals(schema.path("type").asText())) {
            schema.path("properties").properties().forEach(field ->
                    assertFalse(field.getValue().path("description").asText().isBlank(), path + "." + field.getKey()));
        }
        schema.properties().forEach(field -> checkDescriptions(field.getValue(), path + "." + field.getKey()));
    }
}
