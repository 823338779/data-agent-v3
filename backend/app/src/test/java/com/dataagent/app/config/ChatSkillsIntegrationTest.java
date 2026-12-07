package com.dataagent.app.config;

import com.dataagent.model.persistence.CheckpointState;

import com.dataagent.model.account.AccountIdentity;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentEventTypeEnum;
import com.dataagent.model.agent.AgentTerminalStatus;
import com.dataagent.runtime.agent.ModelRequest;
import com.dataagent.runtime.agent.StreamingModelInterceptor;
import com.dataagent.model.api.ChatRequest;
import com.dataagent.app.api.ChatService;
import com.dataagent.app.PostgresSaver;
import com.dataagent.runtime.persistence.Saver;
import com.dataagent.app.account.AccountService;
import com.dataagent.model.account.AccountToolContext;
import java.util.UUID;
import com.dataagent.model.persistence.RunStartContext;
import com.dataagent.persistence.service.GitChangeSetStore;
import com.dataagent.tool.git.GiteaClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.mock.env.MockEnvironment;
import reactor.core.publisher.Flux;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ChatSkillsIntegrationTest {
    private static final UUID USER = UUID.fromString("00000000-0000-0000-0000-000000000001");
    @TempDir
    Path directory;

    @Test
    void injectsStreamingBeansAfterSkillsAndPersistsTheirTransformedResponse() throws Exception {
        skill("source-review", "审查源码", "审查正文");
        List<ModelRequest> requests = new ArrayList<>();
        List<String> completed = new ArrayList<>();
        StreamingModelInterceptor streaming = new StreamingModelInterceptor() {
            public ModelRequest beforeStreamCall(ModelRequest request) {
                requests.add(request);
                return request;
            }
            public ChatResponse onStreamChunk(ChatResponse response, ModelRequest request) {
                return "完成".equals(response.getResult().getOutput().getText())
                        ? new ChatResponse(List.of(new Generation(new AssistantMessage("流式改写完成")))) : response;
            }
            public void afterStreamComplete(AssistantMessage response, ModelRequest request) {
                completed.add(response.getText());
            }
        };
        try (AnnotationConfigApplicationContext context = context(4000, 20, streaming)) {
            when(context.getBean(ChatModel.class).stream(any(Prompt.class))).thenReturn(read("source-review"), answer());
            List<AgentEvent> events = run(context.getBean(ChatService.class), "streaming");
            assertThat(events.get(events.size() - 1).getText()).isEqualTo("流式改写完成");
            assertThat(requests).hasSize(2).allSatisfy(request -> {
                assertThat(request.getSystemMessage().getText()).contains("source-review", "read_skill");
                assertThat(request.getContext()).containsEntry("sessionId", "streaming").containsKey("messages");
            });
            assertThat(completed).hasSize(2).last().isEqualTo("流式改写完成");
            assertSavedWithoutCatalog(context);
        }
    }

    @Test
    void doesNotExecuteSkillInterceptionWhileDecidingWhetherToSummarizeHistory() throws Exception {
        skill("review", "审查源码并评估影响。".repeat(1500), "审查正文");
        try (AnnotationConfigApplicationContext context = context(4000, 1)) {
            ChatModel model = context.getBean(ChatModel.class);
            when(model.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(
                    new Generation(new AssistantMessage("{\"结论\":\"旧任务已完成\"}")))));
            when(model.stream(any(Prompt.class))).thenReturn(answer());
            when(context.getBean(Saver.class).begin(eq(new AccountIdentity(USER)), any(), any(), any(), eq(false))).thenReturn(new RunStartContext("run",
                    CheckpointState.fromLegacy(Map.of("messages", List.of(new SystemMessage("系统规则"), new UserMessage("旧问题"),
                            new AssistantMessage("旧答案".repeat(200))))), true));
            run(context.getBean(ChatService.class), "restored");
            verify(model, never()).call(any(Prompt.class));
            ArgumentCaptor<Prompt> prompt = ArgumentCaptor.forClass(Prompt.class);
            verify(model).stream(prompt.capture());
            assertThat(text(prompt.getValue())).contains("review", "系统规则", "旧答案".repeat(200));
            assertSavedWithoutCatalog(context);
        }
    }

    @Test
    void removesAnObsoleteCatalogBeforeDecidingWhetherToSummarize() {
        try (AnnotationConfigApplicationContext context = context(4000, 1)) {
            ChatModel model = context.getBean(ChatModel.class);
            when(model.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(
                    new Generation(new AssistantMessage("{\"结论\":\"旧任务已完成\"}")))));
            when(model.stream(any(Prompt.class))).thenReturn(answer());
            SystemMessage oldCatalog = SystemMessage.builder().text("已移除技能的旧目录。".repeat(1500))
                    .metadata(Map.of("skillCatalog", true)).build();
            when(context.getBean(Saver.class).begin(eq(new AccountIdentity(USER)), any(), any(), any(), eq(false))).thenReturn(new RunStartContext("run",
                    CheckpointState.fromLegacy(Map.of("messages", List.of(oldCatalog, new SystemMessage("系统规则"), new UserMessage("旧问题"),
                            new AssistantMessage("旧答案".repeat(200))))), true));
            run(context.getBean(ChatService.class), "restored");
            verify(model, never()).call(any(Prompt.class));
            ArgumentCaptor<Prompt> prompt = ArgumentCaptor.forClass(Prompt.class);
            verify(model).stream(prompt.capture());
            assertThat(text(prompt.getValue())).contains("系统规则", "旧答案".repeat(200)).doesNotContain("已移除技能的旧目录");
            assertSavedWithoutCatalog(context);
        }
    }

    @Test
    void loadsOnlyTheChosenSkillAndKeepsOneCatalogAcrossCheckpointRestore() throws Exception {
        skill("source-review", "审查源码时使用", "审查正文：先查源码，再列出证据。");
        skill("time-report", "整理时间报告时使用", "时间报告正文不得提前加载。");
        try (AnnotationConfigApplicationContext context = context()) {
            ChatModel model = context.getBean(ChatModel.class);
            when(model.stream(any(Prompt.class))).thenReturn(read("source-review"), answer(), answer(), answer());
            ChatService chat = context.getBean(ChatService.class);
            List<AgentEvent> events = run(chat, "first");
            AgentEvent loaded = events.stream().filter(event -> event.getType() == AgentEventTypeEnum.TOOL_COMPLETED)
                    .findFirst().orElseThrow();
            assertThat(loaded.getToolCall().isError()).isFalse();
            assertThat(loaded.getToolCall().getResult()).contains("审查正文：先查源码，再列出证据。");

            Saver saver = context.getBean(Saver.class);
            ArgumentCaptor<CheckpointState> checkpoint = ArgumentCaptor.forClass(CheckpointState.class);
            verify(saver).finishCompleted(eq(new AccountIdentity(USER)), eq("run"), any(Integer.class), any(Integer.class), checkpoint.capture(), any());
            assertNoSkillCatalog(checkpoint.getValue());
            when(saver.begin(eq(new AccountIdentity(USER)), eq("first"), any(), any(), eq(false))).thenReturn(new RunStartContext("continued", checkpoint.getValue(), true));
            run(chat, "first");
            run(chat, "unrelated");
            verify(saver, times(3)).finishCompleted(eq(new AccountIdentity(USER)), any(), any(Integer.class), any(Integer.class), checkpoint.capture(), any());
            checkpoint.getAllValues().forEach(ChatSkillsIntegrationTest::assertNoSkillCatalog);

            ArgumentCaptor<Prompt> prompts = ArgumentCaptor.forClass(Prompt.class);
            verify(model, times(4)).stream(prompts.capture());
            List<Prompt> requests = prompts.getAllValues();
            String schema = ((ToolCallingChatOptions) requests.get(0).getOptions()).getToolCallbacks().stream()
                    .filter(tool -> tool.getToolDefinition().name().equals("read_skill"))
                    .findFirst().orElseThrow().getToolDefinition().inputSchema();
            assertThat(JsonMapper.builder().build().readTree(schema).path("required").toString()).contains("skill_name");
            assertThat(schema).doesNotContain("skillName");
            assertThat(text(requests.get(0))).contains("source-review", "审查源码时使用", "time-report", "read_skill")
                    .doesNotContain("审查正文：", "时间报告正文");
            assertThat(text(requests.get(1))).contains("审查正文：").doesNotContain("时间报告正文");
            assertThat(text(requests.get(2))).contains("审查正文：");
            assertThat(text(requests.get(3))).doesNotContain("审查正文：");
            for (Prompt prompt : requests) {
                assertThat(((ToolCallingChatOptions) prompt.getOptions()).getToolCallbacks())
                        .extracting(tool -> tool.getToolDefinition().name()).contains("read_skill", "query_metrics");
                assertThat(prompt.getInstructions().stream().filter(message -> message instanceof SystemMessage
                        && message.getText().contains("source-review"))).hasSize(1);
                assertThat(prompt.getSystemMessage().getText()).startsWith(
                        "你是本平台的数据助手，帮助用户完成业务开发、数据查询和数据分析。\n"
                                + "本平台基于 dbt 的模型与语义层约定进行二次开发。业务模型和指标定义在 dbt 项目中维护，指标平台按环境发布资产并提供查询服务。\n\n可用技能目录");
            }
        }
    }

    @Test
    void reportsUnknownSkillAsAnErrorReceiptAndContinuesTheConversation() {
        try (AnnotationConfigApplicationContext context = context()) {
            when(context.getBean(ChatModel.class).stream(any(Prompt.class)))
                    .thenReturn(read("../../outside"), answer());
            List<AgentEvent> events = run(context.getBean(ChatService.class), "unknown");
            AgentEvent failed = events.stream().filter(event -> event.getType() == AgentEventTypeEnum.TOOL_COMPLETED)
                    .findFirst().orElseThrow();
            assertThat(failed.getToolCall().isError()).isTrue();
            assertThat(failed.getToolCall().getResult()).contains("未找到技能", "../../outside");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "{}", "{\"skill_name\":\"\"}"})
    void keepsInvalidToolInputsInTheExistingErrorReceiptFlow(String input) {
        try (AnnotationConfigApplicationContext context = context()) {
            when(context.getBean(ChatModel.class).stream(any(Prompt.class))).thenReturn(readInput(input), answer());
            List<AgentEvent> events = run(context.getBean(ChatService.class), "invalid-input");
            AgentEvent failed = events.stream().filter(event -> event.getType() == AgentEventTypeEnum.TOOL_COMPLETED)
                    .findFirst().orElseThrow();
            assertThat(failed.getToolCall().isError()).isTrue();
            assertThat(failed.getToolCall().getResult()).isNotBlank();
        }
    }

    private void skill(String name, String description, String body) throws Exception {
        Path folder = Files.createDirectory(directory.resolve(name));
        Files.writeString(folder.resolve("SKILL.md"), "---\nname: " + name + "\ndescription: " + description + "\n---\n" + body);
    }

    private AnnotationConfigApplicationContext context() {
        return context(4000, 20);
    }

    private AnnotationConfigApplicationContext context(int threshold, int retainedMessages,
            StreamingModelInterceptor... streamingInterceptors) {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.setEnvironment(new MockEnvironment()
                .withProperty("app.chat.max-iterations", "5")
                .withProperty("app.chat.max-tokens-before-summary", Integer.toString(threshold))
                .withProperty("app.chat.messages-to-keep", Integer.toString(retainedMessages))
                .withProperty("app.chat.skills.directory", directory.toString()));
        context.registerBean(GiteaClient.class, () -> mock(GiteaClient.class));
        context.registerBean(GitChangeSetStore.class, () -> mock(GitChangeSetStore.class));
        PostgresSaver saver = mock(PostgresSaver.class);
        when(saver.begin(eq(new AccountIdentity(USER)), any(), any(), any(), eq(false))).thenReturn(new RunStartContext("run", CheckpointState.fromLegacy(Map.of()), false));
        context.registerBean(PostgresSaver.class, () -> saver);
        AccountService accounts = mock(AccountService.class);
        when(accounts.toolContext(USER)).thenReturn(new AccountToolContext(USER, "team/docs", "account-secret", 1, null));
        context.registerBean(AccountService.class, () -> accounts);
        context.registerBean(ChatModel.class, () -> mock(ChatModel.class));
        for (int index = 0; index < streamingInterceptors.length; index++) {
            StreamingModelInterceptor interceptor = streamingInterceptors[index];
            context.registerBean("streaming" + index, StreamingModelInterceptor.class, () -> interceptor);
        }
        context.register(ChatConfiguration.class);
        context.scan("com.dataagent.tool.skills", "com.dataagent.runtime.skills");
        context.refresh();
        return context;
    }

    private static Flux<ChatResponse> read(String name) {
        return readInput("{\"skill_name\":\"" + name + "\"}");
    }

    private static Flux<ChatResponse> readInput(String input) {
        AssistantMessage message = AssistantMessage.builder().toolCalls(List.of(new AssistantMessage.ToolCall(
                "read-1", "function", "read_skill", input))).build();
        return Flux.just(new ChatResponse(List.of(new Generation(message))));
    }

    private static Flux<ChatResponse> answer() {
        return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("完成")))));
    }

    private static List<AgentEvent> run(ChatService chat, String session) {
        List<AgentEvent> events = chat.stream(new AccountIdentity(USER), new ChatRequest(session, "请审查源码"))
                .collectList().block(Duration.ofSeconds(10));
        assertThat(events.get(events.size() - 1).getTerminalStatus()).isEqualTo(AgentTerminalStatus.COMPLETED);
        return events;
    }

    private static String text(Prompt prompt) {
        return prompt.getInstructions().stream().map(message -> message instanceof ToolResponseMessage tool
                ? tool.getResults().stream().map(result -> result.toToolResponse().responseData())
                        .collect(java.util.stream.Collectors.joining("\n"))
                : message.getText()).collect(java.util.stream.Collectors.joining("\n"));
    }

    private static void assertNoSkillCatalog(CheckpointState checkpoint) {
        List<?> messages = checkpoint.system().messages();
        assertThat(messages.stream().map(Message.class::cast).filter(SystemMessage.class::isInstance))
                .allSatisfy(message -> {
                    assertThat(message.getMetadata()).doesNotContainKey("skillCatalog");
                    assertThat(message.getText()).doesNotContain("可用技能目录", "source-review", "time-report");
                });
    }

    private static void assertSavedWithoutCatalog(AnnotationConfigApplicationContext context) {
        ArgumentCaptor<CheckpointState> checkpoint = ArgumentCaptor.forClass(CheckpointState.class);
        verify(context.getBean(Saver.class)).finishCompleted(eq(new AccountIdentity(USER)), eq("run"), any(Integer.class), any(Integer.class),
                checkpoint.capture(), any());
        assertNoSkillCatalog(checkpoint.getValue());
    }
}
