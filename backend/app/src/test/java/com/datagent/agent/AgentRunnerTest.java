package com.datagent.agent;

import static org.mockito.Mockito.mock;
import static org.assertj.core.api.Assertions.*;
import com.alibaba.cloud.ai.graph.agent.hook.skills.SkillsAgentHook;
import com.alibaba.cloud.ai.graph.agent.hook.skills.ReadSkillTool;
import com.alibaba.cloud.ai.graph.skills.SkillPromptConstants;
import com.alibaba.cloud.ai.graph.skills.registry.SkillRegistry;
import com.datagent.api.ChatStream;
import com.datagent.api.ChatStream.Frame;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import com.datagent.persistence.SessionStore;
import com.datagent.tool.execution.ToolExecution;
import com.datagent.tool.git.EditModelFilesTool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import com.datagent.session.*;
import com.datagent.memory.*;
import com.datagent.tool.*;
import static com.datagent.support.ChatModelFixture.*;
import com.datagent.persistence.SessionMessage;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.messages.part.OpaquePayload;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.metadata.ChatResponseMetadata;
import org.springframework.ai.chat.metadata.DefaultUsage;
import com.datagent.model.ResponsesModelConfiguration;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;
import tools.jackson.databind.JsonNode;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;

@SpringBootTest
class AgentRunnerTest extends PostgresTest {
    @Autowired
    SessionStore store;
    @Autowired SessionGraph graph;
    @Autowired javax.sql.DataSource dataSource;
    @Autowired AgentDefinition agent;
    @Autowired MemoryTool memoryTool;
    @Autowired
    ToolExecution toolExecution;
    @Autowired ConversationContextService contexts;
    @Autowired MemoryRequestAssembly memories;
    @Autowired tools.jackson.databind.ObjectMapper json;

    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

    private static final String RUN_USAGE = "SELECT * FROM agent_run_usage WHERE run_id = ?";
    private static final String VIEW_MEMORY = "你记住了什么？", ORDINARY = "生成周报";
    private static final String REMOVED_ARCHIVE_TOOL = "read_archive";
    private static final String LIST_DIRECTORY = "list_directory", READ_FILE = "read_file";
    private static final String LEGACY_ARCHIVE = "[DATUS_ARCHIVED] path=pg:";
    private static final String READ_ARGUMENTS = "{\"action\":\"read\"}";
    private static final String MISSING_ACTION = "缺少必填参数：[action]";
    private static final String MISSING_EDIT_FIELDS = "缺少必填参数：[new_string, old_string]";
    private static final String MISSING_TIME_FIELDS = "缺少必填参数：[timestamp, timezone]";
    private static final String CONVERSION_QUESTION = "请记录这次时区换算", RECALL_QUESTION = "刚才换算到哪个时间？";
    private static final String CONVERSION_CALL = "tokyo-conversion", CONVERSION_ACK = "已换算", RECALL_ACK = "完成";
    private static final String CONVERSION_ARGUMENTS = "{\"timestamp\":\"2026-11-26T01:00:00Z\",\"timezone\":\"Asia/Tokyo\"}";
    private static final String TOKYO_TIME = "10:00:00+09:00";
    private static final String TOOL_INTRO = "正在查询时间", TOOL_STREAM_CALL = "stream-lookup", NO_ARGUMENTS = "{}";

    @Test
    @org.springframework.transaction.annotation.Transactional
    void springToolsUseOnlyTheCallingRunsContext() {
        // 验证真实容器发现的全部模型工具，注册表在两个运行中共享同一批 Bean。
        assertThat(agent.conversation(SessionStore.QA).tools()).extracting(callback -> callback.getToolDefinition().name()).containsExactlyInAnyOrder(CurrentTimeTool.NAME,
                ConvertTimezoneTool.NAME, MemoryTool.NAME, LIST_DIRECTORY, READ_FILE,
                "search_assets", "search_metrics", "get_metric_definition", "list_metric_dimensions", "read_resource_source");
        String firstOwner = UUID.randomUUID().toString();
        String secondOwner = UUID.randomUUID().toString();
        String first = store.beginRun(store.createSession(firstOwner, ENVIRONMENT_ID), VIEW_MEMORY);
        String second = store.beginRun(store.createSession(secondOwner, ENVIRONMENT_ID), ORDINARY);
        jdbc.update("INSERT INTO agent_memory(agent_key,content,revision) VALUES (?,?,1)", firstOwner, VIEW_MEMORY);
        jdbc.update("INSERT INTO agent_memory(agent_key,content,revision) VALUES (?,?,1)", secondOwner, ORDINARY);
        List<Message> messages = List.of();
        SessionMessage.ToolCall read = new SessionMessage.ToolCall(firstOwner, MemoryTool.NAME, READ_ARGUMENTS);

        // 相同工具输入随各自运行读取不同的 Agent 记忆。
        SessionMessage assistant = SessionMessage.assistant("", List.of(read));
        int firstSeq = store.append(first, assistant);
        int secondSeq = store.append(second, assistant);
        ToolCallback memory = org.springframework.ai.support.ToolCallbacks.from(memoryTool)[0];
        assertThat(json.readTree(memory.getToolDefinition().inputSchema())
                .path("properties").has("revision")).isFalse();
        assertThat(toolExecution.invoke(memory, first, firstSeq, read, messages, 1, () -> {}).content()).contains(VIEW_MEMORY).doesNotContain("revision");
        assertThat(toolExecution.invoke(memory, second, secondSeq, read, messages, 1, () -> {}).content()).contains(ORDINARY);
        ToolInvocation unbound = new ToolInvocation(read, null, messages, json, () -> fail("缺少记忆读写入口时不应启动"));
        assertThat(unbound.execute(memory.getToolDefinition(), ctx -> memory.call(read.arguments(), ctx.context())).success()).isFalse();
        List<Map<String, String>> invalid = List.of(Map.of(MemoryTool.ACTION, MemoryTool.READ, MemoryTool.CONTENT, ORDINARY),
                Map.of(), Map.of(MemoryTool.ACTION, MemoryTool.EDIT));
        for (Map<String, String> arguments : invalid) {
            SessionMessage.ToolCall denied = new SessionMessage.ToolCall(firstOwner, MemoryTool.NAME, json.writeValueAsString(arguments));
            int seq = store.append(first, SessionMessage.assistant("", List.of(denied)));
            SessionMessage rejected = toolExecution.invoke(memory, first, seq, denied, messages, 1, () -> fail("无效操作不应启动"));
            assertThat(rejected.success()).isFalse();
            // 通用必填参数与操作专属参数均应出现在对应的失败回执中。
            if (arguments.isEmpty()) assertThat(rejected.content()).contains(MISSING_ACTION);
            if (MemoryTool.EDIT.equals(arguments.get(MemoryTool.ACTION))) assertThat(rejected.content()).contains(MISSING_EDIT_FIELDS);
        }

        // 已结束的运行可以重放既有回执；尚无回执的新调用被运行时拒绝。
        int pendingSeq = store.append(first, assistant);
        store.fail(first, ORDINARY);
        assertThat(toolExecution.invoke(memory, first, firstSeq, read, messages, 1,
                () -> fail("重放不应启动工具")).success()).isTrue();
        assertThatThrownBy(() -> toolExecution.invoke(memory, first, pendingSeq, read, messages, 1, () -> fail("已结束的运行不应启动工具")))
                .hasMessageContaining("运行已结束");
    }

    @Test void completedGraphIsTheSourceOfTheNextTurn() {
        String session = store.createSession(agent.key(), ENVIRONMENT_ID, "alice");
        AgentRunner runner = new AgentRunner(store, toolExecution, agent, streaming(request ->
                reply("图中的回答")), contexts, memories, graph);
        var invocation = store.openTurn(session, SessionMessage.user(ORDINARY));
        String first = invocation.runId();
        assertThat(store.snapshot(session).runs().getFirst().messages()).isEmpty();
        runner.execute(invocation, mock(AgentRunner.Listener.class));
        assertThat(store.snapshot(session).runs().getFirst().messages()).first().isEqualTo(SessionMessage.user(ORDINARY));
        String second = store.beginRun(session, VIEW_MEMORY);
        assertThat(store.graphRun(second).checkpointId()).isNotBlank();
        assertThat(store.graphRun(second).loginName()).isEqualTo("alice");
        jdbc.update("UPDATE agent_message SET payload=jsonb_set(payload,'{content}',to_jsonb('界面副本'::text)) WHERE run_id=? AND seq=1", first);
        List<Prompt> captured = new ArrayList<>();
        new AgentRunner(store, toolExecution, agent, streaming(request -> {
            captured.add(request);
            return reply(ORDINARY);
        }), contexts, memories, new SessionGraph(dataSource, json)).execute(store.graphRun(second), mock(AgentRunner.Listener.class));
        assertThat(captured.getFirst().getInstructions().toString()).contains("图中的回答").doesNotContain("界面副本");
    }

    private void assertFrameworkTools(Prompt request) {
        // 全部业务工具契约与框架技能工具一起发布。
        List<JsonNode> actual = definitions(request).stream().map(this::wireSchema).<JsonNode>map(json::valueToTree).toList();
        assertThat(actual).containsAll(businessSchemas().stream().<JsonNode>map(json::valueToTree).toList());
        assertThat(definitions(request)).extracting(ToolDefinition::name)
                .contains(ReadSkillTool.READ_SKILL, "search_skills", "disable_skill").doesNotHaveDuplicates();
    }

    /** 从注册给框架的真实回调读取契约，核对发给模型的工具名、说明和参数。 */
    private List<Map<String, Object>> businessSchemas() {
        return agent.conversation(SessionStore.QA).tools().stream().map(ToolCallback::getToolDefinition).map(this::wireSchema).toList();
    }

    private Map<String, Object> wireSchema(ToolDefinition definition) {
        return Map.of("type", "function", "name", definition.name(), "description", definition.description(),
                "parameters", json.readTree(definition.inputSchema()), "strict", false);
    }

    @Test void restartedRuntimeRecallsOnlyThisSessionsToolResult() {
        String session = store.createSession(agent.key(), ENVIRONMENT_ID);
        String other = store.createSession(agent.key(), ENVIRONMENT_ID);
        AtomicInteger steps = new AtomicInteger();
        // 第一轮的答案不透露计算值，追问只能从工具回执中找到它。
        AgentRunner first = new AgentRunner(store, toolExecution, agent, streaming(request ->
                steps.getAndIncrement() == 0
                        ? toolReply("", toolCall(CONVERSION_CALL, ConvertTimezoneTool.NAME, CONVERSION_ARGUMENTS))
                        : reply(CONVERSION_ACK)), contexts, memories, graph);
        first.execute(store.openTurn(session, SessionMessage.user(CONVERSION_QUESTION)), mock(AgentRunner.Listener.class));

        // 新的运行时和图存储只共享数据库，并交错打开两个会话。
        List<Prompt> inputs = new ArrayList<>();
        AgentRunner restarted = new AgentRunner(store, toolExecution, agent, streaming(request -> {
            inputs.add(request);
            return reply(RECALL_ACK);
        }), contexts, memories, new SessionGraph(dataSource, json));
        restarted.execute(store.openTurn(other, SessionMessage.user(RECALL_QUESTION)), mock(AgentRunner.Listener.class));
        restarted.execute(store.openTurn(session, SessionMessage.user(RECALL_QUESTION)), mock(AgentRunner.Listener.class));
        assertThat(inputs).hasSize(2);
        assertThat(results(inputs.getFirst())).noneMatch(row -> CONVERSION_CALL.equals(row.id()));
        assertThat(results(inputs.getLast())).filteredOn(row -> CONVERSION_CALL.equals(row.id()))
                .singleElement().satisfies(row -> assertThat(resultText(row)).contains(TOKYO_TIME));
    }

    @Test void recordsFailedBusinessAttemptWithoutInventingTokenCounts() {
        // 运行进入模型之后抛错，依然应记录一次业务调用，两个 token 维度均未知。
        String session = store.createSession(agent.key(), ENVIRONMENT_ID);
        String run = store.beginRun(session, "模拟断流");
        ChatModel broken = streaming(request -> { throw new IllegalStateException("模型断流"); });
        new AgentRunner(store, toolExecution, agent, broken, contexts, memories, graph)
                .execute(store.graphRun(run), mock(AgentRunner.Listener.class));
        assertThat(jdbc.queryForMap(RUN_USAGE, run)).containsEntry("business_calls", 1L)
                .containsEntry("summary_calls", 0L).containsEntry("input_tokens", null)
                .containsEntry("output_tokens", null).containsEntry("input_reported_calls", 0L);
    }

    @Test void streamedTextAndItsToolCallShareTheAssistantPosition() {
        String session = store.createSession(agent.key(), ENVIRONMENT_ID);
        AtomicInteger requests = new AtomicInteger();
        List<Frame> events = new ArrayList<>();
        // 同一条助手消息先产生正文，再交付工具调用。框架应先交付正文事件再执行工具。
        AgentRunner runner = new AgentRunner(store, toolExecution, agent, streaming(input -> {
            if (requests.getAndIncrement() == 0) {
                return Flux.just(delta(TOOL_INTRO)).concatWith(toolReply("", toolCall(TOOL_STREAM_CALL, CurrentTimeTool.NAME, NO_ARGUMENTS)));
            }
            return reply(RECALL_ACK);
        }), contexts, memories, graph);
        ChatStream.write(runner, store.openTurn(session, SessionMessage.user(ORDINARY)), events::add);
        assertThat(events).extracting(Frame::type)
                .containsExactly(Frame.STARTED, Frame.DELTA, Frame.TOOL_STARTED, Frame.TOOL_FINISHED, Frame.DELTA, Frame.COMPLETED);
        assertThat(events).extracting(Frame::seq).containsExactly(1L, 2L, 3L, 4L, 5L, 6L);
        assertThat(events.subList(1, 4)).extracting(Frame::messageSeq).containsOnly(1);
        assertThat(events.get(1).text()).isEqualTo(TOOL_INTRO);
    }

    @Test void explicitMemoryPersistsAcrossSessionsWithTheSameTools() {
        jdbc.update("DELETE FROM agent_memory WHERE agent_key = ?", agent.key());
        String first = store.createSession(agent.key(), ENVIRONMENT_ID);
        AtomicInteger calls = new AtomicInteger();
        List<Prompt> requests = new ArrayList<>();
        AgentRunner runner = new AgentRunner(store, toolExecution, agent, streaming(request -> {
            requests.add(request);
            if (calls.getAndIncrement() == 0) {
                return toolReply("", toolCall("save", MemoryTool.NAME,
                        "{\"action\":\"add\",\"content\":\"经营周报默认用万元\"}"));
            }
            return reply("完成");
        }), contexts, memories, graph);
        ArrayList<Frame> events = new ArrayList<>();
        ChatStream.write(runner, store.openTurn(first, SessionMessage.user("以后经营周报默认用万元")), events::add);
        ChatStream.write(runner, store.openTurn(store.createSession(agent.key(), ENVIRONMENT_ID), SessionMessage.user("生成经营周报")), events::add);
        assertThat(definitions(requests.getFirst()).toString()).contains(MemoryTool.NAME);
        assertFrameworkTools(requests.getLast());
        assertThat(requests.getLast().getSystemMessage().getText()).contains("经营周报默认用万元");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM agent_memory WHERE agent_key = ?", Integer.class, agent.key()))
                .isEqualTo(1);
        assertThat(store.snapshot(first).runs().getFirst().messages()).filteredOn(row -> "save".equals(row.toolCallId()))
                .singleElement().satisfies(row -> assertThat(row.success()).isTrue());
        jdbc.update("DELETE FROM agent_memory WHERE agent_key = ?", agent.key());
    }

    @Test void crossSessionUpdateIsVisibleOnNextBusinessCallAndAddUsesLatestSnapshot() {
        String key = "memory-refresh-" + UUID.randomUUID();
        String session = store.createSession(key, ENVIRONMENT_ID);
        jdbc.update("INSERT INTO agent_memory(agent_key,content,revision) VALUES (?,?,1)", key, "周报默认用万元");
        AtomicInteger calls = new AtomicInteger();
        ArrayList<Frame> events = new ArrayList<>();
        ChatModel model = streaming(input -> {
            assertFrameworkTools(input);
            if (calls.getAndIncrement() == 0) {
                assertThat(input.getSystemMessage().getText()).contains("周报默认用万元");
                jdbc.update("UPDATE agent_memory SET content = ?, revision = 2 WHERE agent_key = ?", "周报默认用元", key);
                return toolReply("", toolCall("add", MemoryTool.NAME,
                        "{\"action\":\"add\",\"content\":\"日报默认用元\"}"));
            }
            assertThat(input.getSystemMessage().getText()).contains("周报默认用元").doesNotContain("周报默认用万元");
            assertThat(lastResult(input).isError()).isFalse();
            assertThat(resultText(lastResult(input))).contains("added");
            assertThat(input.getSystemMessage().getText()).contains("日报默认用元");
            return reply("完成");
        });
        try {
            ChatStream.write(new AgentRunner(store, toolExecution, agent, model, contexts, memories, graph),
                    store.openTurn(session, SessionMessage.user("这次周报用元")), events::add);
            assertThat(events.getLast().type()).isEqualTo(Frame.COMPLETED);
            assertThat(jdbc.queryForObject("SELECT revision FROM agent_memory WHERE agent_key = ?", Long.class, key)).isEqualTo(3);
        } finally {
            jdbc.update("DELETE FROM agent_memory WHERE agent_key = ?", key);
        }
    }

    @Test void committedMemoryRemainsWhenAnswerFailsAndExplicitForgetClearsBody() {
        String key = "memory-forget-" + UUID.randomUUID();
        String session = store.createSession(key, ENVIRONMENT_ID);
        String preference = "经营周报默认用万元";
        AtomicInteger calls = new AtomicInteger();
        ArrayList<Frame> events = new ArrayList<>();
        ChatModel model = streaming(input -> switch (calls.getAndIncrement()) {
            case 0 -> toolReply("", toolCall("same-id", MemoryTool.NAME,
                    json.writeValueAsString(Map.of(MemoryTool.ACTION, MemoryTool.ADD, MemoryTool.CONTENT, preference))));
            case 1 -> throw new IllegalStateException("模型断流");
            case 2 -> toolReply("", toolCall("same-id", MemoryTool.NAME,
                    json.writeValueAsString(Map.of(MemoryTool.ACTION, MemoryTool.EDIT,
                            MemoryTool.OLD, preference, MemoryTool.NEW, ""))));
            default -> {
                assertThat(input.getSystemMessage().getText()).contains("<memory>\n\"\"\n</memory>");
                yield reply("已遗忘");
            }
        });
        AgentRunner runner = new AgentRunner(store, toolExecution, agent, model, contexts, memories, graph);
        try {
            ChatStream.write(runner, store.openTurn(session, SessionMessage.user("以后" + preference)), events::add);
            assertThat(events.getLast().type()).isEqualTo(Frame.FAILED);
            assertThat(store.snapshot(session).runs().getFirst().messages()).filteredOn(row -> "same-id".equals(row.toolCallId()))
                    .singleElement().satisfies(row -> assertThat(row.success()).isTrue());
            assertThat(jdbc.queryForObject("SELECT content FROM agent_memory WHERE agent_key = ?", String.class, key)).isEqualTo(preference);
            ChatStream.write(runner, store.openTurn(session, SessionMessage.user("忘记「" + preference + "」")), events::add);
            assertThat(events.getLast().type()).isEqualTo(Frame.COMPLETED);
            assertThat(jdbc.queryForObject("SELECT revision FROM agent_memory WHERE agent_key = ?", Long.class, key)).isEqualTo(2);
        } finally {
            jdbc.update("DELETE FROM agent_memory WHERE agent_key = ?", key);
        }
    }

    @Test void readMemoryReturnsTheCurrentSnapshotWithinOneQuestion() {
        String key = "memory-read-" + UUID.randomUUID();
        String session = store.createSession(key, ENVIRONMENT_ID);
        String run = store.beginRun(session, "你记住了什么？");
        String sentinel = "读取曾经的偏好原文";
        jdbc.update("INSERT INTO agent_memory(agent_key,content,revision) VALUES (?,?,1)", key, sentinel);
        AtomicInteger calls = new AtomicInteger();
        ArrayList<Frame> events = new ArrayList<>();
        ChatModel model = streaming(input -> {
            if (calls.getAndIncrement() == 0) {
                assertThat(definitions(input).toString()).contains(MemoryTool.NAME);
                return toolReply("", toolCall("read", MemoryTool.NAME, READ_ARGUMENTS));
            }
            assertFrameworkTools(input);
            assertThat(input.getSystemMessage().getText()).contains(sentinel);
            assertThat(results(input)).filteredOn(row -> "read".equals(row.id()))
                    .singleElement().satisfies(row -> assertThat(resultText(row)).contains(sentinel));
            assertThat(input.getInstructions().getLast()).isInstanceOf(org.springframework.ai.chat.messages.ToolResponseMessage.class);
            assertThat(resultText(lastResult(input))).contains(sentinel);
            return reply(sentinel);
        });
        try {
            ChatStream.write(new AgentRunner(store, toolExecution, agent, model, contexts, memories, graph), store.graphRun(run), events::add);
            assertThat(events.getLast().type()).isEqualTo(Frame.COMPLETED);
            assertThat(store.snapshot(session).runs().getFirst().messages()).filteredOn(row -> "read".equals(row.toolCallId()))
                    .singleElement().satisfies(row -> {
                        assertThat(row.content()).contains(sentinel);
                        assertThat(row.success()).isTrue();
                    });
            assertThat(jdbc.queryForObject("SELECT content FROM agent_memory WHERE agent_key = ?", String.class, key)).isEqualTo(sentinel);
        } finally {
            jdbc.update("DELETE FROM agent_memory WHERE agent_key = ?", key);
        }
    }

    @Test void multipleCallsAndSelfCorrectionKeepOriginalIds() {
        AtomicInteger step = new AtomicInteger();
        List<Prompt> inputs = new ArrayList<>();
        var firstTrace = new ReasoningPart(null, null, new OpaquePayload("openai", "reasoning", "first-private-trace"), Map.of());
        var secondTrace = new ReasoningPart(null, null, new OpaquePayload("openai", "reasoning", "second-private-trace"), Map.of());
        ChatModel model = streaming(request -> {
            inputs.add(request);
            return switch (step.incrementAndGet()) {
                case 1 -> Flux.just(response(AssistantMessage.builder().reasoning(firstTrace).toolCalls(List.of(toolCall("1", "current_time", "{}"),
                        toolCall("2", "convert_timezone", "{}"))).build()));
                case 2 -> Flux.just(response(AssistantMessage.builder().reasoning(secondTrace).toolCalls(List.of(toolCall("3", "convert_timezone",
                        "{\"timestamp\":\"2026-11-26T01:00:00Z\",\"timezone\":\"Asia/Tokyo\"}"))).build()));
                default -> reply("东京 10 点");
            };
        });
        String session = store.createSession(agent.key(), ENVIRONMENT_ID);
        AgentRunner runner = new AgentRunner(store, toolExecution, agent, model, contexts, memories, graph);
        ArrayList<Frame> events = new ArrayList<>();
        ChatStream.write(runner, store.openTurn(session, SessionMessage.user("东京")), events::add);
        assertThat(results(inputs.get(1))).extracting(ToolResultPart::id).containsSequence("1", "2");
        assertThat(lastResult(inputs.get(1)).isError()).isTrue();
        assertThat(resultText(lastResult(inputs.get(1)))).contains(MISSING_TIME_FIELDS);
        assertThat(resultText(lastResult(inputs.get(2)))).contains("10:00:00+09:00");
        assertThat(events).extracting(Frame::type).containsExactly("run.started", "tool.started", "tool.finished",
                "tool.finished", "tool.started", "tool.finished", "text.delta", "run.completed");
        assertThat(events.getLast().messageSeq()).isEqualTo(6);
        ChatStream.write(runner, store.openTurn(session, SessionMessage.user("刚才")), events::add);
        // 错误回执和后续修正都在同一工具链，下一轮、会话快照和事件不携带推理。
        assertThat(inputs.stream().map(prompt -> prompt.getInstructions().stream()
                .filter(AssistantMessage.class::isInstance).map(AssistantMessage.class::cast)
                .flatMap(message -> message.getReasoning().stream()).map(ReasoningPart::payload).toList()))
                .containsExactly(List.of(), List.of(firstTrace.payload()), List.of(firstTrace.payload(), secondTrace.payload()), List.of());
        assertThat(json.writeValueAsString(store.snapshot(session))).doesNotContain("private-trace");
        assertThat(json.writeValueAsString(events)).doesNotContain("private-trace");
        assertThat(inputs.getLast().getInstructions()).extracting(Message::getText).contains("东京 10 点", "刚才");
    }

    @ParameterizedTest
    @ValueSource(strings = {"帮我梳理一下已有偏好", "/memory-organization 只看周报", "/memory-organize 只看周报"})
    void passesOriginalRequestAndLetsModelLoadTheSkill(String user) {
        String skill = "memory-organization";
        String session = store.createSession(agent.key(), ENVIRONMENT_ID);
        AtomicInteger steps = new AtomicInteger();
        List<Frame> events = new ArrayList<>();
        ChatModel model = streaming(request -> {
            // 普通请求包含目录和工具定义，工作步骤应在成功的工具回执中才出现。
            assertThat(request.getSystemMessage().getText()).containsSubsequence("你是 Data Agent。", "## 工具调用", "## 可用技能",
                    "<available_skills>", skill, "</available_skills>", "## 长期记忆", "<memory>")
                    .doesNotContain("### Memory Organization");
            assertThat(definitions(request)).anyMatch(schema -> ReadSkillTool.READ_SKILL.equals(schema.name()));
            return switch (steps.getAndIncrement()) {
                case 0 -> {
                    assertThat(request.getInstructions().getLast().getText()).isEqualTo(user);
                    yield toolReply("", toolCall("unknown", ReadSkillTool.READ_SKILL,
                            json.writeValueAsString(Map.of("skill_name", "../unlisted"))));
                }
                case 1 -> {
                    var failure = lastResult(request);
                    assertThat(failure.isError()).isTrue();
                    assertThat(resultText(failure)).contains("Skill not found", "../unlisted");
                    yield toolReply("", toolCall("known", ReadSkillTool.READ_SKILL,
                            json.writeValueAsString(Map.of("skill_name", skill))));
                }
                default -> {
                    var receipt = lastResult(request);
                    assertThat(receipt.id()).isEqualTo("known");
                    assertThat(receipt.isError()).isFalse();
                    assertThat(resultText(receipt))
                            .contains("### Memory Organization", "不执行修改或遗忘").doesNotContain("### Session Summarize");
                    yield reply("整理完成");
                }
            };
        });
        ChatStream.write(new AgentRunner(store, toolExecution, agent, model, contexts, memories, graph),
                store.openTurn(session, SessionMessage.user(user)), events::add);
        assertThat(events.getLast().type()).isEqualTo(Frame.COMPLETED);
        assertThat(steps.get()).isEqualTo(3);
    }

    @Test void longConversationCompactsAndNextRunReadsPersistedCheckpoint() {
        String session = store.createSession(agent.key(), ENVIRONMENT_ID);
        for (int i = 1; i <= 12; i++) {
            String run = store.beginRun(session, i == 1 ? "只统计已支付订单" : "q".repeat(360));
            store.finish(run, SessionMessage.assistant("a".repeat(360), List.of()));
        }
        ConversationContextService smallWindow = windowWithRegisteredTools(6380);
        ChatModel model = streaming(request -> {
            if (definitions(request).isEmpty()) {
                assertThat(request.getOptions().getMaxTokens()).isEqualTo(256);
                return reply("只统计已支付订单");
            }
            assertThat(request.getOptions().getMaxTokens()).isEqualTo(512);
            assertThat(request.getInstructions()).extracting(Message::getText)
                    .anyMatch(text -> text.contains("会话历史摘要") && text.contains("已支付"));
            return reply("按地区查询已支付订单");
        });
        AgentRunner runner = new AgentRunner(store, toolExecution, agent, model, smallWindow, memories, graph);
        ArrayList<Frame> events = new ArrayList<>();
        ChatStream.write(runner, store.openTurn(session, SessionMessage.user("按地区拆分")), events::add);
        assertThat(events.getLast().type()).isEqualTo("run.completed");
        assertThat(store.snapshot(session).runs().getFirst().messages().getFirst().content()).isEqualTo("只统计已支付订单");
        String next = store.beginRun(session, "继续");
        String checkpointText = store.context(next).checkpoint().summary();
        assertThat(checkpointText).contains("已支付");
        assertThat(checkpointText).doesNotContain(LEGACY_ARCHIVE);
        ChatStream.write(runner, store.graphRun(next), events::add);
        assertThat(events.getLast().type()).isEqualTo("run.completed");
    }

    @Test void longToolChainCompactsInRunWithoutPersistingSyntheticMessages() {
        String session = store.createSession(agent.key(), ENVIRONMENT_ID);
        ConversationContextService smallWindow = windowWithRegisteredTools(5580);
        // 用空白构造较大的真实协议参数，当前工具仍只执行一次同样的只读动作。
        AtomicInteger callNo = new AtomicInteger();
        AtomicInteger summaryNo = new AtomicInteger();
        String original = "把查询结果按地区展示";
        ChatModel model = streaming(request -> {
            if (definitions(request).isEmpty()) {
                // 记忆的固定提示词占用预算，可能需要折叠两批；仍逐批核对真实来源。
                int summary = summaryNo.incrementAndGet();
                assertThat(request.getUserMessage().getText()).contains("inRun", "large-" + summary)
                        .doesNotContain("<memory>", "<available_skills>");
                assertThat(request.getSystemMessage().getText()).doesNotContain("<memory>", "<available_skills>");
                return withUsage(reply("已完成前面的时间查询，继续使用结果"), 30, 2);
            }
            // 第一笔和最后一笔业务调用上报实际用量，第二笔不上报；已报告的零输出也计数。
            var response = switch (callNo.incrementAndGet()) {
                case 1, 2 -> toolReply("", toolCall("large-" + callNo.get(),
                        "current_time", "{}" + " ".repeat(2450)));
                default -> {
                    assertThat(request.getInstructions()).extracting(Message::getText).contains(original)
                            .anyMatch(text -> text.contains("本轮已完成工作"));
                    assertThat(results(request)).extracting(ToolResultPart::id).doesNotContain("large-1");
                    yield reply("处理完成");
                }
            };
            return switch (callNo.get()) {
                case 1 -> withUsage(response, 100, 3);
                case 3 -> withUsage(response, 80, 0);
                default -> response;
            };
        });
        ArrayList<Frame> events = new ArrayList<>();
        ChatStream.write(new AgentRunner(store, toolExecution, agent, model, smallWindow, memories, graph),
                store.openTurn(session, SessionMessage.user(original)), events::add);
        assertThat(events.getLast().type()).isEqualTo("run.completed");
        assertThat(events.stream().filter(e -> "tool.started".equals(e.type()))).hasSize(2);
        assertThat(summaryNo.get()).isPositive();
        String runId = store.snapshot(session).runs().getLast().id();
        assertThat(jdbc.queryForMap(RUN_USAGE, runId)).containsEntry("business_calls", 3L)
                .containsEntry("summary_calls", (long) summaryNo.get())
                .containsEntry("input_tokens", 180L + 30L * summaryNo.get())
                .containsEntry("output_tokens", 3L + 2L * summaryNo.get())
                .containsEntry("input_reported_calls", 2L + summaryNo.get())
                .containsEntry("output_reported_calls", 2L + summaryNo.get());
        assertThat(store.snapshot(session).runs().getLast().messages()).extracting(SessionMessage::toolCallId)
                .contains("large-1", "large-2");
        assertThat(store.snapshot(session).runs().getLast().messages()).extracting(SessionMessage::content)
                .noneMatch(text -> text.contains("本轮已完成工作"));
    }

    private static Flux<ChatResponse> withUsage(Flux<ChatResponse> response, int input, int output) {
        var metadata = ChatResponseMetadata.builder().usage(new DefaultUsage(input, output)).build();
        return response.map(chunk -> new ChatResponse(chunk.getResults(), metadata));
    }

    private ConversationContextService windowWithRegisteredTools(int baseWindow) {
        // 补偿新增接口固定字节，保留测试原来留给聊天与工具回执的空间。
        List<Map<String, Object>> platform = businessSchemas().stream()
                .filter(definition -> com.datagent.tool.asset.PlatformAssetTool.isPlatform((String) definition.get("name")))
                .toList();
        // 固定留给对话的容量。注册表在每台机器生成不同长度的路径，按真实请求字节计入固定开销。
        SkillsAgentHook hook = agent.skills(SessionStore.QA);
        SkillRegistry registry = hook.getSkillRegistry();
        String catalog = SkillPromptConstants.buildSkillsPrompt(hook.listSkills(), registry, registry.getSystemPromptTemplate());
        int skills = hook.getTools().stream().map(ToolCallback::getToolDefinition)
                .mapToInt(definition -> json.writeValueAsBytes(wireSchema(definition)).length + 1).sum();
        int window = baseWindow + json.writeValueAsBytes(catalog).length + json.writeValueAsBytes(platform).length - 1 + skills;
        return new ConversationContextService(json, window, 512, 256);
    }

    @Test void recentQuestionUsesInlineHistoryWithoutOfferingCoordinateLookup() {
        String session = store.createSession(agent.key(), ENVIRONMENT_ID);
        String previous = store.beginRun(session, "现在几点了？");
        store.finish(previous, SessionMessage.assistant("上午九点", List.of()));
        ChatModel model = streaming(request -> {
            assertThat(definitions(request).toString()).doesNotContain(REMOVED_ARCHIVE_TOOL, "read_conversation_message");
            assertThat(request.getInstructions()).extracting(Message::getText)
                    .contains("现在几点了？", "我刚才的问题是什么？");
            return reply("现在几点了？");
        });
        ArrayList<Frame> events = new ArrayList<>();
        ChatStream.write(new AgentRunner(store, toolExecution, agent, model, contexts, memories, graph),
                store.openTurn(session, SessionMessage.user("我刚才的问题是什么？")), events::add);
        assertThat(events.getLast().type()).isEqualTo(Frame.COMPLETED);
    }

    @Test void resumesLegacyCheckpointWithoutOfferingArchiveLookup() {
        String session = store.createSession(agent.key(), ENVIRONMENT_ID);
        String first = store.beginRun(session, ORDINARY);
        store.finish(first, SessionMessage.assistant(ORDINARY, List.of()));
        String folded = store.beginRun(session, ORDINARY);
        String summary = "旧摘要";
        store.finishWithContext(folded, SessionMessage.assistant(ORDINARY, List.of()),
                new SessionStore.Checkpoint(1, summary + "\n" + LEGACY_ARCHIVE + "a".repeat(64)));
        ChatModel model = streaming(request -> {
            assertThat(definitions(request).toString()).doesNotContain(REMOVED_ARCHIVE_TOOL);
            assertThat(request.getInstructions()).extracting(Message::getText)
                    .anyMatch(text -> text.contains(summary)).noneMatch(text -> text.contains(LEGACY_ARCHIVE));
            return reply(ORDINARY);
        });
        new AgentRunner(store, toolExecution, agent, model, contexts, memories, graph).execute(store.openTurn(session, SessionMessage.user(ORDINARY)), mock(AgentRunner.Listener.class));
    }

    @Test void boundedToolPreviewPreservesOriginalHistory() {
        String session = store.createSession(agent.key(), ENVIRONMENT_ID);
        String historic = store.beginRun(session, ORDINARY);
        String prefix = "甲".repeat(999);
        String full = prefix + "😀" + "未截断的尾部".repeat(80);
        SessionMessage.ToolCall call = new SessionMessage.ToolCall("report", "report", "{}");
        store.append(historic, SessionMessage.assistant("", List.of(call)));
        store.append(historic, SessionMessage.result(call, full, true));
        store.finish(historic, SessionMessage.assistant(ORDINARY, List.of()));
        for (int i = 0; i < 4; i++) {
            store.finish(store.beginRun(session, ORDINARY), SessionMessage.assistant(ORDINARY, List.of()));
        }

        // 老结果的预览保留调用配对和 Unicode 边界，聊天记录仍可查看全文。
        ChatModel model = streaming(request -> {
            assertThat(results(request)).filteredOn(message -> call.id().equals(message.id()))
                    .singleElement().satisfies(message -> assertThat(resultText(message)).isEqualTo(prefix + "…（工具结果已截短）"));
            return reply(ORDINARY);
        });
        ArrayList<Frame> events = new ArrayList<>();
        ChatStream.write(new AgentRunner(store, toolExecution, agent, model, contexts, memories, graph), store.openTurn(session, SessionMessage.user(ORDINARY)), events::add);
        assertThat(events.getLast().type()).isEqualTo(Frame.COMPLETED);
        assertThat(store.snapshot(session).runs().getFirst().messages()).extracting(SessionMessage::content).contains(full);
    }

    @Test void multipleToolsRunForOneQuestionInTheirOriginalOrder() {
        String session = store.createSession(agent.key(), ENVIRONMENT_ID);
        String run = store.beginRun(session, "首问");
        AtomicInteger calls = new AtomicInteger();
        ArrayList<Frame> events = new ArrayList<>();
        var first = toolCall("a", "current_time", "{}");
        var second = toolCall("b", "current_time", "{}");
        ChatModel fake = streaming(request -> {
            if (calls.incrementAndGet() == 1) return toolReply("", first, second);
            assertThat(request.getInstructions()).extracting(message -> message.getMessageType().getValue())
                    .containsSubsequence("user", "assistant", "tool");
            assertThat(results(request)).extracting(ToolResultPart::id).containsExactly("a", "b");
            return reply("完成");
        });
        ChatStream.write(new AgentRunner(store, toolExecution, agent, fake, contexts, memories, graph), store.graphRun(run), events::add);
        assertThat(events.stream().filter(e -> Frame.TOOL_STARTED.equals(e.type())))
                .extracting(e -> e.call().id()).containsExactly("a", "b");
        assertThat(events.getLast().type()).isEqualTo(Frame.COMPLETED);
        SessionStore.RunView transcript = store.snapshot(session).runs().getFirst();
        assertThat(transcript.messages()).extracting(SessionMessage::role)
                .containsExactly(SessionMessage.USER, SessionMessage.ASSISTANT, SessionMessage.TOOL, SessionMessage.TOOL, SessionMessage.ASSISTANT);
    }

    @Test void failedAnswerKeepsPartialTextOnceAndRetainsTheLastCheckpoint() {
        String session = store.createSession(agent.key(), ENVIRONMENT_ID);
        String old = store.beginRun(session, "旧口径");
        store.finish(old, SessionMessage.assistant("旧回答", List.of()));
        String saved = store.beginRun(session, "已总结");
        SessionStore.Checkpoint checkpoint = new SessionStore.Checkpoint(1, "已确认旧口径");
        store.finishWithContext(saved, SessionMessage.assistant("已保存", List.of()), checkpoint);
        String run = store.beginRun(session, "首问");
        ChatModel failure = streaming(request -> {
            return Flux.just(delta("已显示回答")).concatWith(Flux.error(new IllegalStateException("模型不可用")));
        });
        ArrayList<Frame> events = new ArrayList<>();
        ChatStream.write(new AgentRunner(store, toolExecution, agent, failure, contexts, memories, graph), store.graphRun(run), events::add);
        assertThat(events.getLast().type()).isEqualTo(Frame.FAILED);
        SessionStore.RunView failed = store.snapshot(session).runs().getLast();
        assertThat(failed.messages()).extracting(SessionMessage::content).containsExactly("首问", "已显示回答");
        String next = store.beginRun(session, "下一轮");
        assertThat(store.context(next).checkpoint()).isEqualTo(checkpoint);
        assertThat(store.context(next).history()).extracting(SessionStore.RunView::id).doesNotContain(run);
        store.fail(next, "结束");
    }

    @Test void stopsOnThirtiethRequest() {
        String session = store.createSession(agent.key(), ENVIRONMENT_ID);
        AtomicInteger count = new AtomicInteger();
        AgentRunner runner = new AgentRunner(store, toolExecution, agent, streaming(request ->
                toolReply("", toolCall("t" + count.incrementAndGet(), "current_time", "{}"))), contexts, memories, graph);
        ArrayList<Frame> events = new ArrayList<>();
        ChatStream.write(runner, store.openTurn(session, SessionMessage.user("loop")), events::add);
        assertThat(count.get()).isEqualTo(30);
        assertThat(events.stream().filter(e -> "tool.started".equals(e.type())).count()).isEqualTo(29);
        assertThat(events.stream().filter(e -> "run.failed".equals(e.type())).count()).isEqualTo(1);
        assertThat(store.snapshot(session).activeRunId()).isNull();
    }

    @Test void interruptedStreamPreservesPartialTextAndReleasesSession() {
        String session = store.createSession(agent.key(), ENVIRONMENT_ID);
        AgentRunner runner = new AgentRunner(store, toolExecution, agent, streaming(request -> {
            return Flux.just(delta("未完成")).concatWith(Flux.error(new IllegalStateException("连接中断")));
        }), contexts, memories, graph);
        ArrayList<Frame> events = new ArrayList<>();
        ChatStream.write(runner, store.openTurn(session, SessionMessage.user("hi")), events::add);
        assertThat(events.getLast().type()).isEqualTo("run.failed");
        assertThat(store.snapshot(session).runs().getLast().messages().getLast().content()).isEqualTo("未完成");
        String emptyRun = store.beginRun(session, "empty");
        ChatStream.write(new AgentRunner(store, toolExecution, agent, streaming(request ->
                reply(" ")), contexts, memories, graph), store.graphRun(emptyRun), events::add);
        SessionStore.RunView failed = store.snapshot(session).runs().getLast();
        assertThat(failed.status()).isEqualTo("FAILED");
        assertThat(failed.messages()).extracting(SessionMessage::role).containsExactly(SessionMessage.USER);
        assertThat(jdbc.queryForMap(RUN_USAGE, emptyRun)).containsEntry("business_calls", 3L);
    }

    @Test void retriesOnlyTheInterruptedExchangeThenUsesTheSuccessfulToolSummary() throws Exception {
        // 用真实 SSE 流模拟 Ollama：工具已执行，续答断流，再次请求只返回推理。
        String tool = "data: {\"type\":\"response.completed\",\"response\":{\"id\":\"resp_test\",\"model\":\"model\",\"created_at\":1,\"status\":\"completed\",\"output\":["
                + "{\"type\":\"function_call\",\"call_id\":\"a\",\"name\":\"current_time\",\"arguments\":\"{}\"}]}}\n\n";
        String thought = "data: {\"type\":\"response.reasoning_summary_text.delta\",\"output_index\":0,\"delta\":\"private-trace\"}\n\n";
        String empty = thought + "data: {\"type\":\"response.completed\",\"response\":{\"id\":\"resp_test\",\"model\":\"model\",\"created_at\":1,\"status\":\"completed\",\"output\":["
                + "{\"type\":\"reasoning\",\"id\":\"rs_test\",\"encrypted_content\":\"private-trace\",\"summary\":[]}]}}\n\n";
        String answered = "data: {\"type\":\"response.completed\",\"response\":{\"id\":\"resp_test\",\"model\":\"model\",\"created_at\":1,\"status\":\"completed\",\"output\":["
                + "{\"type\":\"message\",\"id\":\"msg_test\",\"status\":\"completed\",\"role\":\"assistant\",\"content\":[{\"type\":\"output_text\",\"annotations\":[],\"text\":\"已回答新问题\"}]}]}}\n\n";
        List<String> responses = List.of(tool, thought, empty, empty, answered);
        List<String> requests = new CopyOnWriteArrayList<>();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                requests.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
                exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write(responses.get(requests.size() - 1).getBytes(StandardCharsets.UTF_8));
            }
        });
        server.start();
        var configuration = new ResponsesModelConfiguration();
        var sdk = configuration.openAiClient(URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/responses"),
                "", Duration.ofSeconds(5));
        try {
            ChatModel client = configuration.responsesChatModel(sdk);
            AgentRunner runner = new AgentRunner(store, toolExecution, agent, client, contexts, memories, graph);
            String session = store.createSession(agent.key(), ENVIRONMENT_ID);
            String run = store.beginRun(session, "现在几点？");
            List<Frame> events = new ArrayList<>();
            ChatStream.write(runner, store.graphRun(run), events::add);
            assertThat(requests).hasSize(3);
            // 框架先发布 Hook 工具，业务工具按注册顺序跟随。核对两者在真实 HTTP 请求中的顺序和定义。
            List<JsonNode> definitions = List.copyOf(json.readTree(requests.getFirst()).path("tools").values());
            assertThat(definitions.getFirst().path("name").asString()).isEqualTo(ReadSkillTool.READ_SKILL);
            List<Object> businessNames = businessSchemas().stream().map(definition -> definition.get("name")).toList();
            JsonNode timeTool = definitions.stream().filter(definition -> businessNames.contains(definition.path("name").asString()))
                    .findFirst().orElseThrow();
            assertThat(timeTool.path("type").asString()).isEqualTo("function");
            assertThat(timeTool.path("name").asString()).isEqualTo(CurrentTimeTool.NAME);
            assertThat(timeTool.path("parameters").isObject()).isTrue();
            assertThat(requests.get(2)).isEqualTo(requests.get(1));
            assertThat(events).filteredOn(e -> Frame.TOOL_STARTED.equals(e.type())).hasSize(1);
            assertThat(events.getLast().type()).isEqualTo(Frame.COMPLETED);
            var messages = store.snapshot(session).runs().getLast().messages();
            String timestamp = json.readTree(messages.get(2).content()).path("timestamp").asString();
            assertThat(events.getLast().text()).contains(timestamp).isEqualTo(messages.getLast().content());
            assertThat(jdbc.queryForMap(RUN_USAGE, run)).containsEntry("business_calls", 3L);

            // 新一轮只有推理时重试，交付本轮正文，不复用上轮工具摘要。
            ChatStream.write(runner, store.openTurn(session, SessionMessage.user("另一个问题")), events::add);
            assertThat(requests).hasSize(5);
            assertThat(json.readTree(requests.get(4)).path("input")).isEqualTo(json.readTree(requests.get(3)).path("input"));
            assertThat(json.readTree(requests.get(4)).path("instructions").asString()).contains("上次响应没有可见回答");
            assertThat(events.getLast().type()).isEqualTo(Frame.COMPLETED);
            assertThat(events.getLast().text()).isEqualTo("已回答新问题");
            assertThat(json.writeValueAsString(store.snapshot(session))).doesNotContain("private-trace");
        } finally {
            sdk.close();
            server.stop(0);
        }
    }

    @Test void boundsRetriesAndPreservesAlreadyDeliveredText() {
        // 没有交付正文时最多尝试三次；已交付部分正文的请求只尝试一次。
        for (boolean emitted : List.of(false, true)) {
            String session = store.createSession(agent.key(), ENVIRONMENT_ID);
            String run = store.beginRun(session, ORDINARY);
            ChatModel interrupted = streaming(request -> {
                var failure = Flux.<ChatResponse>error(new java.io.EOFException("模型连接中断"));
                return emitted ? Flux.just(delta("已显示部分")).concatWith(failure) : failure;
            });
            List<Frame> events = new ArrayList<>();
            ChatStream.write(new AgentRunner(store, toolExecution, agent, interrupted, contexts, memories, graph), store.graphRun(run), events::add);
            assertThat(events.getLast().type()).isEqualTo(Frame.FAILED);
            assertThat(jdbc.queryForMap(RUN_USAGE, run)).containsEntry("business_calls", emitted ? 1L : 3L);
            if (emitted) {
                assertThat(store.snapshot(session).runs().getLast().messages().getLast().content()).isEqualTo("已显示部分");
            }
        }
    }

    @Test void nextQuestionCannotUsePreviousRunsToolSummaryAsItsAnswer() {
        String session = store.createSession(agent.key(), ENVIRONMENT_ID);
        AtomicInteger calls = new AtomicInteger();
        ChatModel client = streaming(request -> {
            if (calls.incrementAndGet() == 1) {
                return toolReply("正在查询时间", toolCall("a", CurrentTimeTool.NAME, "{}"));
            }
            return Flux.just(response(AssistantMessage.builder().reasoning(ReasoningPart.of("仅推理")).build()));
        });
        AgentRunner runner = new AgentRunner(store, toolExecution, agent, client, contexts, memories, graph);
        List<Frame> events = new ArrayList<>();
        // 第一问允许用该轮的成功工具结果回答；新问题必须独立取得结果。
        ChatStream.write(runner, store.openTurn(session, SessionMessage.user("现在几点？")), events::add);
        assertThat(events.getLast().type()).isEqualTo(Frame.COMPLETED);
        ChatStream.write(runner, store.openTurn(session, SessionMessage.user(ORDINARY)), events::add);
        assertThat(calls.get()).isEqualTo(5);
        assertThat(events.getLast().type()).isEqualTo(Frame.FAILED);
        assertThat(events.getLast().text()).contains("模型未返回回答");
        assertThat(store.snapshot(session).runs().getLast().messages()).containsExactly(SessionMessage.user(ORDINARY));
    }

    @Test void qaAgentRejectsModelingToolEvenWhenTheModelRequestsIt() {
        String session = store.createSession(agent.key(), ENVIRONMENT_ID);
        var edit = toolCall(TOOL_STREAM_CALL, EditModelFilesTool.NAME, NO_ARGUMENTS);
        AtomicInteger attempts = new AtomicInteger();
        ChatModel client = streaming(request -> {
            // 模型主动给出未登记的工具名时，工具节点返回带原调用 ID 的失败回执。
            if (attempts.getAndIncrement() == 0) {
                assertThat(definitions(request)).extracting(ToolDefinition::name).doesNotContain(edit.name());
                return toolReply("", edit);
            }
            var result = lastResult(request);
            assertThat(result.id()).isEqualTo(edit.id());
            assertThat(result.isError()).isTrue();
            assertThat(resultText(result)).contains("Tool not available");
            return reply(ORDINARY);
        });
        List<Frame> events = new ArrayList<>();
        ChatStream.write(new AgentRunner(store, toolExecution, agent, client, contexts, memories, graph),
                store.openTurn(session, SessionMessage.user(ORDINARY)), events::add);
        assertThat(attempts.get()).isEqualTo(2);
        assertThat(events.getLast().type()).isEqualTo(Frame.COMPLETED);
    }

    @Test void modelCanCorrectAnArgumentRejectedByTheNativeTool() {
        String session = store.createSession(agent.key(), ENVIRONMENT_ID);
        AtomicInteger attempts = new AtomicInteger();
        ChatModel client = streaming(request -> {
            // 第一次的 JSON 类型正确，时区值由带 @Tool 的方法本身校验。
            if (attempts.getAndIncrement() == 0) return toolReply("", toolCall(
                    CONVERSION_CALL, ConvertTimezoneTool.NAME, CONVERSION_ARGUMENTS.replace("Asia/Tokyo", "Mars")));
            var result = lastResult(request);
            if (result.isError()) {
                assertThat(resultText(result)).contains("目标时区");
                return toolReply("", toolCall(TOOL_STREAM_CALL, ConvertTimezoneTool.NAME, CONVERSION_ARGUMENTS));
            }
            assertThat(resultText(result)).contains(TOKYO_TIME);
            return reply(CONVERSION_ACK);
        });
        List<Frame> events = new ArrayList<>();
        ChatStream.write(new AgentRunner(store, toolExecution, agent, client, contexts, memories, graph),
                store.openTurn(session, SessionMessage.user(CONVERSION_QUESTION)), events::add);
        assertThat(attempts.get()).isEqualTo(3);
        assertThat(events).filteredOn(e -> Frame.TOOL_STARTED.equals(e.type())).hasSize(1);
        assertThat(events.getLast().type()).isEqualTo(Frame.COMPLETED);
    }

    @Test void failedToolCannotBePresentedAsACompletedOperation() {
        String session = store.createSession(agent.key(), ENVIRONMENT_ID);
        AtomicInteger attempts = new AtomicInteger();
        ChatModel client = streaming(request -> {
            if (attempts.incrementAndGet() == 1) {
                return toolReply("已完成换算", toolCall("a", CurrentTimeTool.NAME, "{}"),
                        toolCall("b", ConvertTimezoneTool.NAME, "{}"));
            }
            return Flux.just(response(AssistantMessage.builder().reasoning(ReasoningPart.of("仅推理")).build()));
        });
        List<Frame> events = new ArrayList<>();
        ChatStream.write(new AgentRunner(store, toolExecution, agent, client, contexts, memories, graph),
                store.openTurn(session, SessionMessage.user(ORDINARY)), events::add);
        assertThat(attempts.get()).isEqualTo(4);
        assertThat(events.getLast().type()).isEqualTo(Frame.FAILED);
        assertThat(events.getLast().text()).contains("模型未返回回答");
        assertThat(events).filteredOn(e -> Frame.TOOL_STARTED.equals(e.type())).hasSize(1);
        assertThat(events).filteredOn(e -> e.result() != null && Boolean.FALSE.equals(e.result().success())).hasSize(1);
    }
}
