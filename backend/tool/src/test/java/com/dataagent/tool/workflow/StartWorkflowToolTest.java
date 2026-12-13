package com.dataagent.tool.workflow;

import java.util.Map;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StartWorkflowToolTest {
    @Test
    void schemaListsOnlyCurrentRegistrationsInNameOrder() {
        JsonMapper json = JsonMapper.builder().build();
        StartWorkflowTool tool = new StartWorkflowTool(Map.of("sales", "销售分析", "dbt", "建模"));
        JsonNode schema = json.readTree(tool.getToolDefinition().inputSchema());
        assertEquals(json.readTree("[\"dbt\",\"sales\"]"), schema.at("/properties/workflow/enum"));
        assertTrue(schema.at("/properties/workflow/description").asString().contains("工作流"));
        assertTrue("按月汇总销售额".matches(schema.at("/properties/request/pattern").asString()));

        StartWorkflowTool other = new StartWorkflowTool(Map.of("report", "报表"));
        JsonNode otherSchema = json.readTree(other.getToolDefinition().inputSchema());
        assertEquals(json.readTree("[\"report\"]"), otherSchema.at("/properties/workflow/enum"));
    }
}
