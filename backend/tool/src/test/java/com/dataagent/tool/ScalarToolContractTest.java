package com.dataagent.tool;

import com.dataagent.model.calculation.ArithmeticOperation;
import com.dataagent.model.calculation.CalculateArguments;
import com.dataagent.model.time.DaysBetweenArguments;
import java.math.BigDecimal;
import java.time.ZonedDateTime;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

class ScalarToolContractTest {
    private final CalculateTool calculator = new CalculateTool();
    private final DaysBetweenTool days = new DaysBetweenTool();
    private final ToolContext context = new ToolContext(Map.of());

    @Test
    void schemasDescribeDatesAndTimeZonesBeforeExecution() {
        JsonMapper json = JsonMapper.builder().build();
        JsonNode dates = json.readTree(days.getToolDefinition().inputSchema());
        assertEquals("date", dates.at("/properties/startDate/format").asString());
        assertEquals("date", dates.at("/properties/endDate/format").asString());
        JsonNode conversion = json.readTree(new ConvertTimeZoneTool().getToolDefinition().inputSchema());
        assertEquals("date-time", conversion.at("/properties/dateTime/format").asString());
        assertTrue(conversion.at("/properties/dateTime/description").asString().contains("偏移"));
        assertTrue(conversion.at("/properties/targetZone/description").asString().contains("IANA"));
        JsonNode current = json.readTree(new CurrentTimeTool().getToolDefinition().inputSchema());
        assertTrue(current.at("/properties/zone/description").asString().contains("IANA"));
    }

    @Test
    void returnsTypedScalarValues() {
        DaysBetweenArguments dates = new DaysBetweenArguments("2024-02-28", "2024-03-02");
        CalculateArguments sum = new CalculateArguments(ArithmeticOperation.ADD, BigDecimal.ONE, new BigDecimal("2"));
        assertEquals(3L, days.execute(dates, context).days());
        assertEquals(new BigDecimal("3"), calculator.execute(sum, context).result());
        assertEquals("日期格式无效，请使用 ISO 日期。", days.execute(new DaysBetweenArguments("bad", "2024-03-02"), context).error());
    }

    @Test
    void preservesScalarEncoding() {
        assertEquals("3", calculator.call("{\"operation\":\"ADD\",\"left\":1,\"right\":2}"));
        assertEquals("\"3\"", days.call("{\"startDate\":\"2024-02-28\",\"endDate\":\"2024-03-02\"}", context));
        assertEquals("\"日期格式无效，请使用 ISO 日期。\"", days.call("{\"startDate\":\"bad\",\"endDate\":\"2024-03-02\"}"));
        assertEquals("\"请提供开始日期和结束日期。\"", days.call("{}"));
    }

    @Test
    void preservesTimeAndFailureCases() {
        assertEquals("\"-3\"", days.call("{\"startDate\":\"2024-03-02\",\"endDate\":\"2024-02-28\"}"));
        String now = new CurrentTimeTool().call("{\"zone\":\"Asia/Tokyo\"}");
        assertEquals("Asia/Tokyo", ZonedDateTime.parse(JsonMapper.builder().build().readTree(now).asString()).getZone().getId());
        assertEquals("\"2026-12-03T13:30:00+09:00[Asia/Tokyo]\"", new ConvertTimeZoneTool().call(
                "{\"dateTime\":\"2026-12-02T23:30:00-05:00\",\"targetZone\":\"Asia/Tokyo\"}"));
        assertThrows(ArithmeticException.class, () -> calculator.call("{\"operation\":\"DIVIDE\",\"left\":1,\"right\":0}"));
    }
}
