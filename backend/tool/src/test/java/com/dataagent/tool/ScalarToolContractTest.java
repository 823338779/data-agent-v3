package com.dataagent.tool;

import java.time.ZonedDateTime;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ScalarToolContractTest {

    @Test
    void schemasDescribeDatesAndTimeZonesBeforeExecution() {
        JsonMapper json = JsonMapper.builder().build();
        JsonNode conversion = json.readTree(new ConvertTimeZoneTool().getToolDefinition().inputSchema());
        assertEquals("date-time", conversion.at("/properties/dateTime/format").asString());
        assertTrue(conversion.at("/properties/dateTime/description").asString().contains("偏移"));
        assertTrue(conversion.at("/properties/targetZone/description").asString().contains("IANA"));
        JsonNode current = json.readTree(new CurrentTimeTool().getToolDefinition().inputSchema());
        assertTrue(current.at("/properties/zone/description").asString().contains("IANA"));
    }

    @Test
    void preservesTimeAndFailureCases() {
        String now = new CurrentTimeTool().call("{\"zone\":\"Asia/Tokyo\"}");
        assertEquals("Asia/Tokyo", ZonedDateTime.parse(JsonMapper.builder().build().readTree(now).asString()).getZone().getId());
        assertEquals("\"2026-12-03T13:30:00+09:00[Asia/Tokyo]\"", new ConvertTimeZoneTool().call(
                "{\"dateTime\":\"2026-12-02T23:30:00-05:00\",\"targetZone\":\"Asia/Tokyo\"}"));
    }
}
