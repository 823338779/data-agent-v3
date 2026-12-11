package com.dataagent.tool;

import com.dataagent.model.git.GitChangeSet;
import com.dataagent.model.git.GitChangeSetRepository;
import com.dataagent.model.memory.MemoryStore;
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
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import static org.junit.jupiter.api.Assertions.*;

class ToolSchemaContractTest {
    @TempDir Path skillsDirectory;

    @Test void toolDefinitionsKeepNamesPropertiesAndRequiredFields() throws Exception {
        GitChangeSetRepository changeSetRepository = new GitChangeSetRepository() {
            public Optional<GitChangeSet> find(UUID userId, String sessionId) { return Optional.empty(); }
            public void save(UUID userId, GitChangeSet changeSet) { throw new AssertionError("schema must not write"); }
            public void delete(UUID userId, String sessionId) { throw new AssertionError("schema must not delete"); }
        };
        GitChangeSetService changeSets = new GitChangeSetService(changeSetRepository);
        GitRepositoryFactory repositories = new GitRepositoryFactory(new GiteaClient("http://127.0.0.1:1/api/v1"), changeSetRepository);
        check(new CalculateTool(), "calculate", Set.of("operation", "left", "right"), Set.of("operation", "left", "right"));
        check(new CurrentTimeTool(), "current_time", Set.of("zone"), Set.of("zone"));
        check(new ConvertTimeZoneTool(), "convert_time_zone", Set.of("dateTime", "targetZone"), Set.of("dateTime", "targetZone"));
        check(new DaysBetweenTool(), "days_between", Set.of("startDate", "endDate"), Set.of("startDate", "endDate"));
        check(new GitBeginEditTool(changeSets, repositories), "git_begin_edit", Set.of("branch"), Set.of("branch"));
        check(new GitBranchesTool(repositories), "git_branches", Set.of("page"), Set.of());
        check(new GitCommitTool(changeSets, repositories), "git_commit", Set.of("message"), Set.of("message"));
        check(new GitDiffTool(changeSets), "git_diff", Set.of("path"), Set.of());
        check(new GitDiscardTool(changeSets), "git_discard", Set.of("path"), Set.of());
        check(new GitEditTool(changeSets, repositories), "git_edit", Set.of("path", "operation", "oldText", "newText"), Set.of("path", "operation"));
        check(new GitListTool(repositories), "git_list", Set.of("branch", "path", "offset"), Set.of("branch"));
        check(new GitReadTool(repositories), "git_read", Set.of("branch", "path", "startLine", "endLine"), Set.of("branch", "path"));
        check(new GitSearchTool(repositories), "git_search", Set.of("branch", "query", "target", "path", "offset"), Set.of("branch", "query"));
        check(new ReadSkillTool(new FileSystemSkillRegistry(skillsDirectory)), "read_skill", Set.of("skill_name", "reference"), Set.of("skill_name"));
        check(new AskUserTool(), "ask_user", Set.of("question", "options"), Set.of("question"));
        check(new StartWorkflowTool(Map.of("dbt", "建模")), "startWorkFlow", Set.of("workflow", "request"), Set.of("workflow", "request"));
        JsonNode calculator = new ObjectMapper().readTree(new CalculateTool().getToolDefinition().inputSchema());
        Set<String> operations = new HashSet<>();
        calculator.path("properties").path("operation").path("enum").forEach(value -> operations.add(value.asText()));
        assertEquals(Set.of("ADD", "SUBTRACT", "MULTIPLY", "DIVIDE"), operations);
    }

    @Test void memoryDefinitionsKeepLegacyNames() throws Exception {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.registerBean(MemoryStore.class, () -> new MemoryStore() {
                public Optional<Map<String, Object>> findValue(UUID userId, List<String> namespace, String key) {
                    throw new AssertionError("schema must not read");
                }
                public void put(UUID userId, List<String> namespace, String key, Map<String, Object> value) {
                    throw new AssertionError("schema must not write");
                }
            });
            context.scan("com.dataagent.tool.memory");
            context.refresh();
            check(context.getBean("getMemory", ToolCallback.class), "getMemory", Set.of("namespace", "key"), Set.of("namespace", "key"));
            check(context.getBean("saveMemory", ToolCallback.class), "saveMemory", Set.of("namespace", "key", "value"), Set.of("namespace", "key", "value"));
        }
    }

    @Test void workflowSelectionReadsLegacyArguments() {
        StartWorkflowTool.StartWorkflowArguments selection = new StartWorkflowTool(Map.of("dbt", "建模"))
                .parseSelection("{\"workflow\":\"dbt\",\"request\":\"建模\"}");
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
