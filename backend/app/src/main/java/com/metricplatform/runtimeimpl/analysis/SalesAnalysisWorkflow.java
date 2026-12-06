package com.metricplatform.runtimeimpl.analysis;

import com.metricplatform.runtimeimpl.workflow.ChatWorkflow;
import com.metricplatform.runtimeimpl.workflow.StateGraph;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.temporal.TemporalAdjusters;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import com.metricplatform.runtimeimpl.workflow.ChildAgent;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import com.metricplatform.runtimeimpl.helper.SummarizationHelper;
import org.springframework.ai.tool.definition.ToolDefinition;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.JsonNode;

/** 销售归因流程。每次请求重建节点动作，跨轮只保存数据与下一节点。 */
public final class SalesAnalysisWorkflow implements ChatWorkflow {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final String INVITATION = "要我对比销售数据，帮你查降幅主要集中在哪里吗？";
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
    private static final ToolCallback CONSENT = action("sales_analysis_consent", "记录用户对分析邀请的决定及明确的指标、日期。",
            FEEDBACK_SCHEMA.formatted("\"decision\":{\"type\":\"string\",\"enum\":[\"accept\",\"decline\"]},", ""));

    private final SalesEvidenceSource source;

    public SalesAnalysisWorkflow(SalesEvidenceSource source) {
        this.source = source;
    }

    private static ToolCallback action(String name, String description, String schema) {
        var definition = ToolDefinition.builder().name(name).description(description).inputSchema(schema).build();
        return new ToolCallback() {
            public ToolDefinition getToolDefinition() { return definition; }
            public String call(String arguments) { return arguments; }
        };
    }

    public String description() { return "分析销售额变化原因"; }

    private static final ToolCallback ASK = action("ask_user", "记录本轮已确认的口径和周期，再向用户询问缺项。",
            FEEDBACK_SCHEMA.formatted("""
                    "question":{"type":"string"},"options":{"type":"array","items":{"type":"string"}},
                    """, "\"question\""));
    private static final ToolCallback COMPLETE = action("complete_sales_node", "按已确认的口径查询或完成当前节点。",
            FEEDBACK_SCHEMA.formatted("\"decision\":{\"type\":\"string\",\"enum\":[\"QUERY\",\"EXIT\",\"SUMMARIZE\"]},", "\"decision\""));

    @Override
    public Reply start(StartRequest request, UUID userId, List<Message> conversation, NodeAgent model) {
        StateGraph.Checkpoint entry = new StateGraph.Checkpoint("analyze", Map.of(
                "flow", "sales-analysis", "analysisId", UUID.randomUUID().toString(), "status", "RUNNING",
                "originalQuestion", request.question(), "askedOn", request.askedAt().atZone(SHANGHAI).toLocalDate().toString(),
                "userReply", request.confirmation(), "receivedAt", request.confirmedAt().toString()));
        List<Message> input = new ArrayList<>(conversation);
        input.add(new UserMessage(request.confirmation()));
        return resume(entry, userId, input, model);
    }

    public Reply resume(StateGraph.Checkpoint checkpoint, UUID userId, List<Message> conversation, NodeAgent model) {
        if ("consent".equals(checkpoint.nextNode())) {
            var response = model.call(prompt("consent", checkpoint.state(), userId, conversation), List.of(CONSENT));
            JsonNode consent = response.getToolCalls().size() == 1 && response.getToolCalls().get(0).name().equals(CONSENT.getToolDefinition().name())
                    ? JSON.readTree(response.getToolCalls().get(0).arguments()) : JSON.createObjectNode().put("answer", response.getText());
            String decision = consent.path("decision").asString("");
            if ("decline".equals(decision) || "cancel".equals(decision)) return new Reply("好的。", Map.of());
            if (!"accept".equals(decision)) {
                var saved = new LinkedHashMap<>(checkpoint.snapshot());
                saved.remove("receivedAt");
                saved.remove("userReply");
                return new Reply(join(consent.path("answer").asString(""), INVITATION), saved);
            }
            var state = fields(checkpoint.state(), consent, userId);
            state.put("analysisId", UUID.randomUUID().toString());
            state.put("status", "RUNNING");
            checkpoint = new StateGraph.Checkpoint("analyze", state);
        }
        // 旧版的固定断点只记录了公开问题；用户的本轮回答作为新节点的首条输入。
        boolean oldDrilldown = "chooseDrilldown".equals(checkpoint.nextNode());
        if (oldDrilldown || "clarify".equals(checkpoint.nextNode())) {
            checkpoint = new StateGraph.Checkpoint(oldDrilldown ? "drilldown" : "analyze", checkpoint.state());
        }
        var graph = new StateGraph()
                .addNode("analyze", state -> interact("analyze", state, userId, conversation, model))
                .addNode("drilldown", state -> interact("drilldown", state, userId,
                        oldDrilldown && !state.containsKey("decision") ? conversation : List.of(), model))
                .addNode("summarize", state -> Map.of("answer", join((String) state.get("explanation"), summary(state)),
                        "status", "COMPLETED"))
                .addConditionalEdges("analyze", state -> (String) state.get("decision"), Map.of(
                        "EXIT", StateGraph.END, "DRILLDOWN", "drilldown", "SUMMARIZE", "summarize"))
                .addConditionalEdges("drilldown", state -> (String) state.get("decision"), Map.of(
                        "EXIT", StateGraph.END, "DRILLDOWN", "drilldown", "SUMMARIZE", "summarize"))
                .addEdge("summarize", StateGraph.END).compile("analyze");
        return reply(graph.resume(checkpoint));
    }

    private List<Message> prompt(String node, Map<String,Object> state, UUID userId, List<Message> conversation) {
        var messages = new ArrayList<Message>();
        var publicState = new LinkedHashMap<>(state);
        for (String key : List.of("child", "childRef", "pendingQuestion", "userReply", "toolCallId", "interruptionId"))
            publicState.remove(key);
        messages.add(new SystemMessage("""
                当前节点：%s。节点启动时的上海日期：%s。业务状态：%s。可用指标定义：%s。
                consent 使用 sales_analysis_consent，仅明确同意才 accept，拒绝 decline；可以一并记录用户确认的字段。
                analyze 和 drilldown 使用 ask_user 询问不明确之处，答疑可在提问中解释。已确认指标和两段日期后，
                单独用 complete_sales_node 提交 QUERY；drilldown 必须先得到用户明确选定的 group 再 QUERY。
                下钻刚开始时向用户展示已有证据，询问是否下钻。用户明确退出时 EXIT；下钻明确要求用已有证据总结时 SUMMARIZE。
                原问题里的上周用 original_last_week，本轮的上周用 last_week；比目标期早一周用 preceding_week。
                ask_user 同时填写本轮新确认的业务字段。已经确认的周期只在用户改选时更新。
                追溯以往回复的相对日期时，按那条回复的上海日期换算为明确的起止日期。只引用给出的证据与定义。
                """.formatted(node, Instant.parse((String)state.get("receivedAt")).atZone(SHANGHAI).toLocalDate(),
                JSON.writeValueAsString(publicState), JSON.writeValueAsString(source == null ? Map.of() : source.definitions(userId)))));
        for (var message : conversation) {
            if (message instanceof UserMessage) messages.add(message);
            else if (message instanceof AssistantMessage assistant && !assistant.getText().isBlank())
                messages.add(new AssistantMessage(assistant.getText()));
            else if (SummarizationHelper.isSummary(message)) messages.add(new UserMessage(message.getText()));
        }
        return messages;
    }

    private Map<String,Object> interact(String node, Map<String,Object> state, UUID userId, List<Message> conversation, NodeAgent model) {
        var child = new ChildAgent((messages, tools) -> model.call(withReplyDates(messages), tools),
                List.of(ASK, COMPLETE), COMPLETE.getToolDefinition().name());
        var actions = node.equals("drilldown") ? List.of("不再下钻，直接总结", "退出分析") : List.of("退出分析");
        var result = child.run(node, state.containsKey("child") ? List.of() : prompt(node,state,userId,conversation), state, actions);
        var input = JSON.readTree(result.arguments());
        if (!result.waiting().isEmpty()) {
            var waiting = fields(state, input, userId);
            waiting.putAll(result.waiting());
            if (node.equals("drilldown") && !state.containsKey("child")) {
                var evidence = strings(state,"evidence");
                waiting.put("answer", join(evidence.get(evidence.size()-1), (String) waiting.get("answer")));
            }
            return waiting;
        }
        String decision = input.path("decision").asString("");
        if ("EXIT".equals(decision)) return Map.of("decision",decision,"status","CANCELLED","answer","已退出本次分析。");
        if ("SUMMARIZE".equals(decision) && node.equals("drilldown"))
            return Map.of("decision",decision,"explanation",input.path("answer").asString(""));
        if (!"QUERY".equals(decision)) throw new IllegalArgumentException("无效的节点决定");
        var fields = fields(state, input, userId);
        if (!fields.containsKey("metric") || !periodSet(fields, "target") || !periodSet(fields, "comparison"))
            throw new IllegalArgumentException("查询需要已确认的指标和两个完整周期");
        if (node.equals("drilldown")) {
            String group = input.path("group").asString("");
            if (!((Map<?,?>) state.get("options")).containsKey(group)) throw new IllegalArgumentException("请选择已有下钻分组");
            var path = strings(state, "path");
            path.add(group);
            fields.put("path", path);
        }
        fields.put("explanation", input.path("answer").asString(""));
        var evidence = query(fields,userId);
        fields.putAll(evidence);
        fields.put("decision", "ask".equals(evidence.get("route")) ? "DRILLDOWN" : "SUMMARIZE");
        for (String key : List.of("child","childRef","pendingQuestion")) fields.remove(key);
        return fields;
    }

    private Map<String,Object> fields(Map<String,Object> state, JsonNode input, UUID userId) {
        var fields = new LinkedHashMap<>(state);
        for (String key : List.of("metric","targetStart","targetEnd","comparisonStart","comparisonEnd")) {
            String value = input.path(key).asString("");
            if (!value.isBlank()) fields.put(key,key.equals("metric") ? value : LocalDate.parse(value).toString());
        }
        if (fields.containsKey("metric") && !fields.get("metric").equals(state.get("metric")))
            fields.put("metricDefinition", source == null ? "尚无可核实的定义" :
                    source.definitions(userId).getOrDefault((String) fields.get("metric"), "尚无可核实的定义"));
        String period = input.path("period").asString("");
        if ("last_week".equals(period) || "original_last_week".equals(period)) {
            LocalDate anchor = "original_last_week".equals(period) ? LocalDate.parse((String) state.get("askedOn"))
                    : Instant.parse((String) state.get("receivedAt")).atZone(SHANGHAI).toLocalDate();
            LocalDate monday = anchor.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).minusWeeks(1);
            fields.put("targetStart", monday.toString());
            fields.put("targetEnd", monday.plusDays(6).toString());
        }
        if ("preceding_week".equals(input.path("comparison").asString(""))) fields.put("comparison", "preceding_week");
        if (input.hasNonNull("comparisonStart") || input.hasNonNull("comparisonEnd")) fields.put("comparison", "explicit");
        if (fields.containsKey("targetStart") && "preceding_week".equals(fields.get("comparison"))
                && !input.hasNonNull("comparisonStart") && !input.hasNonNull("comparisonEnd")) {
            LocalDate target = LocalDate.parse((String) fields.get("targetStart"));
            fields.put("comparisonStart", target.minusWeeks(1).toString());
            fields.put("comparisonEnd", target.minusDays(1).toString());
        }
        return fields;
    }

    private static List<Message> withReplyDates(List<Message> messages) {
        var dates = messages.stream().filter(ToolResponseMessage.class::isInstance)
                .map(message -> message.getMetadata().get("receivedAt")).filter(String.class::isInstance)
                .map(time -> Instant.parse((String) time).atZone(SHANGHAI).toLocalDate()).toList();
        if (dates.isEmpty()) return messages;
        var prompt = new ArrayList<>(messages);
        prompt.set(0, new SystemMessage(messages.get(0).getText() + "\n各次 ask_user 回复的上海日期（按顺序）：" + dates));
        return prompt;
    }

    private static boolean periodSet(Map<String, Object> state, String prefix) {
        String start = (String) state.get(prefix + "Start");
        String end = (String) state.get(prefix + "End");
        return start != null && end != null && start.compareTo(end) <= 0;
    }

    private Map<String, Object> query(Map<String, Object> state, UUID userId) {
        var evidence = strings(state, "evidence");
        var path = strings(state, "path");
        var query = new SalesEvidenceSource.Query((String) state.get("metric"), date(state, "targetStart"),
                date(state, "targetEnd"), date(state, "comparisonStart"), date(state, "comparisonEnd"), path);
        List<SalesEvidenceSource.Row> rows = source == null ? List.of() : source.query(userId, query);
        if (rows.isEmpty()) {
            evidence.add(source == null ? "尚未接入销售数据源，无法核实销售额变化。" : "所选范围没有可比较的销售数据。");
            return Map.of("route", "finish", "evidence", evidence);
        }
        BigDecimal current = BigDecimal.ZERO;
        BigDecimal previous = BigDecimal.ZERO;
        BigDecimal largest = BigDecimal.ZERO;
        String largestGroup = "";
        var options = new LinkedHashMap<String, String>();
        var details = new ArrayList<String>();
        for (var row : rows) {
            var now = new BigDecimal(row.current());
            var before = new BigDecimal(row.previous());
            var decline = before.subtract(now);
            current = current.add(now);
            previous = previous.add(before);
            if (decline.compareTo(largest) > 0) {
                largest = decline;
                largestGroup = row.group();
            }
            if (!row.nextDimension().isBlank()) options.put(row.group(), row.nextDimension());
            details.add(row.group() + "：" + before + " → " + now + "（依据 " + row.source() + "）");
        }
        String change = current.compareTo(previous) >= 0 ? "该范围销售额未下降。"
                : "降额最大的是" + largestGroup + "，减少 " + largest.toPlainString() + "。";
        String result = (path.isEmpty() ? "总体" : String.join(" / ", path)) + "：" + previous + " → " + current
                + "。" + change + "\n" + String.join("\n", details);
        evidence.add(result);
        String route = !options.isEmpty() && current.compareTo(previous) < 0 ? "ask" : "finish";
        return Map.of("route", route, "evidence", evidence, "options", options,
                "answer", join((String) state.get("explanation"), result + "\n要继续下钻吗？可选分组和维度：" + options));
    }

    private static LocalDate date(Map<String, Object> state, String key) {
        return LocalDate.parse((String) state.get(key));
    }

    private static List<String> strings(Map<String, Object> state, String key) {
        var result = new ArrayList<String>();
        if (state.get(key) instanceof List<?> values) values.forEach(value -> result.add((String) value));
        return result;
    }

    private static String summary(Map<String, Object> state) {
        return "指标：" + state.get("metric") + "（" + state.get("metricDefinition") + "）。目标期 " + state.get("targetStart") + " 至 " + state.get("targetEnd")
                + "，对比期 " + state.get("comparisonStart") + " 至 " + state.get("comparisonEnd") + "。\n"
                + String.join("\n", strings(state, "evidence"));
    }



    private static String join(String answer, String question) {
        return answer == null || answer.isBlank() ? question : answer + "\n" + question;
    }

    private static Reply reply(StateGraph.Checkpoint checkpoint) {
        Map<String, Object> saved = new LinkedHashMap<>(checkpoint.state());
        String answer = (String) saved.get("answer");
        saved.remove("interruptionId");
        saved.remove("toolCallId");
        saved.remove("userReply");
        saved.remove("receivedAt");
        saved.remove("route");
        saved.remove("explanation");
        saved.put("nextNode", checkpoint.nextNode());
        return new Reply(answer, saved);
    }
}
