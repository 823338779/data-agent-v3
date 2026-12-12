package com.dataagent.tool;

import com.dataagent.model.tool.WorkflowHandoffResult;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;

import com.dataagent.model.git.*;
import com.dataagent.tool.chat.AskUserTool;
import com.dataagent.tool.git.*;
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
import static org.junit.jupiter.api.Assertions.*;

class ToolSchemaContractTest {
    @TempDir Path skillsDirectory;

    @Test void toolDefinitionsKeepNamesPropertiesAndRequiredFields() throws Exception {
        GitChangeSetRepository changeSetRepository = new SchemaGitChangeSetRepository();
        GitChangeSetService changeSets = new GitChangeSetService(changeSetRepository);
        GitRepositoryFactory repositories = new GitRepositoryFactory(new GiteaClient("http://127.0.0.1:1/api/v1"), changeSetRepository);
        check(new CalculateTool(), "calculate", Set.of("operation", "left", "right"), Set.of("operation", "left", "right"));
        check(new CurrentTimeTool(), "current_time", Set.of("zone"), Set.of("zone"));
        check(new ConvertTimeZoneTool(), "convert_time_zone", Set.of("dateTime", "targetZone"), Set.of("dateTime", "targetZone"));
        check(new DaysBetweenTool(), "days_between", Set.of("startDate", "endDate"), Set.of("startDate", "endDate"));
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
        check(new ReadSkillTool(new FileSystemSkillRegistry(skillsDirectory)), "read_skill", Set.of("skill_name", "reference"), Set.of("skill_name"));
        check(new AskUserTool(), "ask_user", Set.of("question", "options"), Set.of("question"));
        check(new StartWorkflowTool(Map.of("dbt", "建模")), "startWorkFlow", Set.of("workflow", "request"), Set.of("workflow", "request"));
        JsonNode calculator = new ObjectMapper().readTree(new CalculateTool().getToolDefinition().inputSchema());
        Set<String> operations = new HashSet<>();
        calculator.path("properties").path("operation").path("enum").forEach(value -> operations.add(value.asText()));
        assertEquals(Set.of("ADD", "SUBTRACT", "MULTIPLY", "DIVIDE"), operations);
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
        Set<String> actualProperties = new HashSet<>();
        schema.path("properties").fieldNames().forEachRemaining(actualProperties::add);
        Set<String> actualRequired = new HashSet<>();
        schema.path("required").forEach(field -> actualRequired.add(field.asText()));
        assertEquals(properties, actualProperties, name + " properties");
        assertEquals(required, actualRequired, name + " required");
    }
}
