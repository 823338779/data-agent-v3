package com.dataagent.tool;

import com.dataagent.model.tool.WorkflowHandoffResult;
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
    @TempDir Path skillsDirectory;

    @Test void toolDefinitionsKeepNamesPropertiesAndRequiredFields() throws Exception {
        GitChangeSetRepository changeSetRepository = new SchemaGitChangeSetRepository();
        GitChangeSetService changeSets = new GitChangeSetService(changeSetRepository);
        GitRepositoryFactory repositories = new GitRepositoryFactory(new GiteaClient("http://127.0.0.1:1/api/v1"), changeSetRepository);
        AbstractTool<CalculateArguments, CalculateResponse> calculate = new CalculateTool();
        check(calculate, "calculate", Set.of("operation", "left", "right"), Set.of("operation", "left", "right"));
        AbstractTool<CurrentTimeArguments, CurrentTimeResponse> currentTime = new CurrentTimeTool();
        check(currentTime, "current_time", Set.of("zone"), Set.of("zone"));
        AbstractTool<ConvertTimeZoneArguments, ConvertTimeZoneResponse> convertTimeZone = new ConvertTimeZoneTool();
        check(convertTimeZone, "convert_time_zone", Set.of("dateTime", "targetZone"), Set.of("dateTime", "targetZone"));
        AbstractTool<DaysBetweenArguments, DaysBetweenResponse> daysBetween = new DaysBetweenTool();
        check(daysBetween, "days_between", Set.of("startDate", "endDate"), Set.of("startDate", "endDate"));
        AbstractTool<GitBeginEditArguments, GitChangeSetResponse> gitBeginEdit = new GitBeginEditTool(changeSets, repositories);
        check(gitBeginEdit, "git_begin_edit", Set.of("branch"), Set.of("branch"));
        AbstractTool<GitBranchesArguments, GitBranchesResponse> gitBranches = new GitBranchesTool(repositories);
        check(gitBranches, "git_branches", Set.of("page"), Set.of());
        AbstractTool<GitCommitArguments, GitChangeSetResponse> gitCommit = new GitCommitTool(changeSets, repositories);
        check(gitCommit, "git_commit", Set.of("message"), Set.of("message"));
        AbstractTool<GitDiffArguments, GitDiffResponse> gitDiff = new GitDiffTool(changeSets);
        check(gitDiff, "git_diff", Set.of("path"), Set.of());
        AbstractTool<GitDiscardArguments, GitDiscardResponse> gitDiscard = new GitDiscardTool(changeSets);
        check(gitDiscard, "git_discard", Set.of("path"), Set.of());
        AbstractTool<GitEditArguments, GitChangeSetResponse> gitEdit = new GitEditTool(changeSets, repositories);
        check(gitEdit, "git_edit", Set.of("path", "operation", "oldText", "newText"), Set.of("path", "operation"));
        AbstractTool<GitListArguments, GitSnapshotResponse<GitListData>> gitList = new GitListTool(repositories);
        check(gitList, "git_list", Set.of("branch", "path", "offset"), Set.of("branch"));
        AbstractTool<GitReadArguments, GitSnapshotResponse<GitReadData>> gitRead = new GitReadTool(repositories);
        check(gitRead, "git_read", Set.of("branch", "path", "startLine", "endLine"), Set.of("branch", "path"));
        AbstractTool<GitSearchArguments, GitSnapshotResponse<GitSearchData>> gitSearch = new GitSearchTool(repositories);
        check(gitSearch, "git_search", Set.of("branch", "query", "target", "path", "offset"), Set.of("branch", "query"));
        AbstractTool<ReadSkillArguments, ReadSkillResponse> readSkill = new ReadSkillTool(new FileSystemSkillRegistry(skillsDirectory));
        check(readSkill, "read_skill", Set.of("skill_name", "reference"), Set.of("skill_name"));
        check(new AskUserTool(), "ask_user", Set.of("question", "options"), Set.of("question"));
        check(new StartWorkflowTool(Map.of("dbt", "建模")), "startWorkFlow", Set.of("workflow", "request"), Set.of("workflow", "request"));
        JsonNode calculator = new ObjectMapper().readTree(calculate.getToolDefinition().inputSchema());
        Set<String> operations = new HashSet<>();
        calculator.path("properties").path("operation").path("enum").forEach(value -> operations.add(value.asText()));
        assertEquals(Set.of("ADD", "SUBTRACT", "MULTIPLY", "DIVIDE"), operations);
    }

    @Test void contextualToolsKeepTheirArgumentSchemas() throws Exception {
        AbstractTool<SearchKnowledgeArguments, SearchKnowledgeResponse> search = new SearchKnowledgeTool(
                (id, query, kb, limit) -> List.of(), 5);
        check(search, "search_knowledge", Set.of("query", "knowledgeBaseId", "topK"), Set.of("query"));
        AbstractTool<RunPythonArguments, SandboxResult> python = new RunPythonTool((owner, script) -> fail());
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
        RunPythonTool python = new RunPythonTool((owner, script) -> fail());
        JsonNode pythonSchema = json.readTree(python.getToolDefinition().inputSchema());
        assertEquals(json.readTree(JsonSchemaGenerator.generateForType(RunPythonArguments.class)), pythonSchema);
        assertEquals("\\S", pythonSchema.at("/properties/code/pattern").asText());
        assertEquals(65536, pythonSchema.at("/properties/code/maxLength").asInt());
        assertTrue(pythonSchema.at("/properties/code/description").asText().contains("UTF-8"));

        SearchKnowledgeTool search = new SearchKnowledgeTool((id, query, kb, limit) -> List.of(), 5);
        JsonNode knowledge = json.readTree(search.getToolDefinition().inputSchema());
        assertEquals(json.readTree(JsonSchemaGenerator.generateForType(SearchKnowledgeArguments.class)), knowledge);
        assertEquals("uuid", knowledge.at("/properties/knowledgeBaseId/format").asText());
        assertEquals(1, knowledge.at("/properties/topK/minimum").asInt());
        assertEquals(10, knowledge.at("/properties/topK/maximum").asInt());
    }

    @Test void workflowSelectionReadsLegacyArguments() {
        WorkflowHandoffResult selection = new StartWorkflowTool(Map.of("dbt", "建模"))
                .execute(new ToolCall("id", "function", StartWorkflowTool.NAME, "{\"workflow\":\"dbt\",\"request\":\"建模\"}"));
        assertEquals("dbt", selection.workflowName());
        assertEquals("建模", selection.confirmedRequest());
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
