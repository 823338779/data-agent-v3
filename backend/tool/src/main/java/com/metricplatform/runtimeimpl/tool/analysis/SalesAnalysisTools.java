package com.metricplatform.runtimeimpl.tool.analysis;

import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

/** 销售流程提供给模型的节点工具。 */
public final class SalesAnalysisTools {
    private SalesAnalysisTools() {}

    private static final String FEEDBACK_SCHEMA = """
            {"type":"object","properties":{
              %s
              "answer":{"type":"string","description":"针对本轮追问的解释"},
              "metric":{"type":"string","description":"用户明确选定的指标"},
              "targetStart":{"type":"string"},"targetEnd":{"type":"string"},
              "comparisonStart":{"type":"string"},"comparisonEnd":{"type":"string"},
              "period":{"type":"string","enum":["last_week","original_last_week"]},
              "comparison":{"type":"string","enum":["preceding_week"]},
              "group":{"type":"string","description":"从已查分组中选定的下钻对象"}
            },"required":[%s],"additionalProperties":false}
            """;
    public static final ToolCallback CONSENT = action("sales_analysis_consent", "记录用户对分析邀请的决定及明确的指标、日期。",
            FEEDBACK_SCHEMA.formatted("\"decision\":{\"type\":\"string\",\"enum\":[\"accept\",\"decline\"]},", ""));

    public static final ToolCallback ASK = action("ask_user", "记录本轮已确认的口径和周期，再向用户询问缺项。",
            FEEDBACK_SCHEMA.formatted("""
                    "question":{"type":"string"},"options":{"type":"array","items":{"type":"string"}},
                    """, "\"question\""));
    public static final ToolCallback COMPLETE = action("complete_sales_node", "按已确认的口径查询或完成当前节点。",
            FEEDBACK_SCHEMA.formatted("\"decision\":{\"type\":\"string\",\"enum\":[\"QUERY\",\"EXIT\",\"SUMMARIZE\"]},", "\"decision\""));

    private static ToolCallback action(String name, String description, String schema) {
        ToolDefinition definition = ToolDefinition.builder().name(name).description(description).inputSchema(schema).build();
        return new ToolCallback() {
            public ToolDefinition getToolDefinition() { return definition; }
            public String call(String arguments) { return arguments; }
        };
    }
}
