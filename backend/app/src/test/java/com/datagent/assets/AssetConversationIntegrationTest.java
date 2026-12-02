package com.datagent.assets;

import com.datagent.agent.AgentDefinition;
import com.datagent.agent.AgentRunner;
import static com.datagent.support.ChatModelFixture.*;
import com.datagent.persistence.SessionMessage;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;
import com.datagent.persistence.SessionStore;
import com.datagent.session.PostgresTest;
import com.datagent.tool.git.GitSourceResolver.Source;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

/** 使用真实 PostgreSQL 会话、运行器和 Git 分支验证模型可见的资产证据。 */
@SpringBootTest
class AssetConversationIntegrationTest extends PostgresTest {
    private static final String REMOTE = "remote", CACHE = "cache", BRANCH_A = "retail", BRANCH_B = "wholesale";
    private static final String FORMULA_A = "gross_amount - refunds", FORMULA_B = "paid_amount + shipping_fee";
    private static final String PROJECT = "dbt_project.yml", MODELS = "models", SCHEMA = "models/schema.yml";
    /** 第二个部署使用不同文件名，验证模型只能依照目录回执选取路径。 */
    private static final String WHOLESALE_SCHEMA = "models/definitions.yml";
    private static final String PROJECT_YAML = "name: shop\n", ASSET_YAML = """
            metrics:
              - name: sales
                type: simple
                agg: sum
                expr: %s
            """;
    /** 对外工具名及模型能看到的目录项、文件和分页字段。 */
    private static final String LIST_DIRECTORY = "list_directory", READ_FILE = "read_file";
    private static final String ENTRIES = "entries", PATH = "path", TYPE = "type", CONTENT = "content", NEXT = "nextOffset";
    private static final String DIRECTORY = "directory", FILE = "file";
    private static final String BROWSE = "{}", EMPTY = "", QUESTION = "当前环境的销售额公式是什么？", ANSWER = "销售额公式为 ";
    /** 临时仓库中的提交说明。 */
    private static final String COMMIT_MESSAGE = "sales";
    private static final Pattern EXPRESSION = Pattern.compile("expr: ([a-z_]+ [+-] [a-z_]+)");
    private static final String ORDINARY = "按中文排版", DERIVED = "由上一轮销售公式推导出的结论";
    /** JUnit 在测试类结束时清理两条分支及后端对象缓存。 */
    @TempDir static Path work;
    /** 分支的真实提交号，由各自的 Git 提交产生。 */
    private static String retailSha, wholesaleSha;
    @MockitoBean MetricPlatformClient platform;
    @MockitoBean ChatModel model;
    @Autowired ObjectMapper json;
    @Autowired SessionStore sessions;
    @Autowired AgentDefinition agent;
    @Autowired AgentRunner runner;

    @DynamicPropertySource
    static void gitProperties(DynamicPropertyRegistry registry) {
        // 后端只能读取本用例的远端，缓存也隔离在同一临时目录。
        registry.add("agent.assets.git.repository", () -> work.resolve(REMOTE).toString());
        registry.add("agent.assets.git.cache", () -> work.resolve(CACHE).toString());
    }

    @BeforeAll
    static void createBranches() throws Exception {
        // 两个部署对同一个 dbt 资源给出不同公式，能识别错读环境和缓存串用。
        Path repository = Files.createDirectory(work.resolve(REMOTE));
        git(repository, "init", "-b", BRANCH_A);
        Files.createDirectory(repository.resolve(MODELS));
        Files.writeString(repository.resolve(PROJECT), PROJECT_YAML);
        retailSha = commitFormula(repository, SCHEMA, FORMULA_A);
        git(repository, "switch", "-c", BRANCH_B);
        Files.move(repository.resolve(SCHEMA), repository.resolve(WHOLESALE_SCHEMA));
        wholesaleSha = commitFormula(repository, WHOLESALE_SCHEMA, FORMULA_B);
    }

    @BeforeEach void configureModel() {
        stubModelOptions(model);
    }

    @Test
    void sameQuestionReturnsOnlyTheFormulaFromEachBoundEnvironment() {
        UUID retail = publish(BRANCH_A, retailSha), wholesale = publish(BRANCH_B, wholesaleSha);
        answerFromFiles();

        // 分别核对最终落库回答和工具原文，另一个部署的公式不能出现在消息中。
        assertFormula(ask(retail), FORMULA_A, FORMULA_B);
        assertFormula(ask(wholesale), FORMULA_B, FORMULA_A);
        verify(model, times(8)).stream(any(Prompt.class));
    }

    @Test
    void emptyArgumentsBrowseTheBoundEnvironmentWithoutExposingDeploymentDetails() {
        UUID environment = UUID.randomUUID();
        UUID build = publish(environment, BRANCH_A, retailSha);
        answerFromFiles();
        assertFormula(ask(environment), FORMULA_A, FORMULA_B);

        // 四次模型输入覆盖提示词、工具定义、调用参数和后续回执，均只能看到仓库内的相对路径。
        ArgumentCaptor<Prompt> inputs = ArgumentCaptor.forClass(Prompt.class);
        verify(model, times(4)).stream(inputs.capture());
        for (Prompt input : inputs.getAllValues()) {
            assertThat(input.getSystemMessage().getText() + definitions(input) + input.getInstructions()).doesNotContain(
                    work.getFileName().toString(), BRANCH_A, BRANCH_B, retailSha, wholesaleSha,
                    environment.toString(), build.toString());
        }
    }

    @Test
    void mismatchedDeploymentStopsBeforeAnotherModelRequest() {
        // 平台将另一个分支的真实提交号错误地声明为当前生效版本。
        UUID environment = publish(BRANCH_A, wholesaleSha);
        when(model.stream(any(Prompt.class))).thenReturn(requestTool(LIST_DIRECTORY, BROWSE),
                reply(ANSWER));
        SessionStore.RunView run = ask(environment);
        assertThat(run.status()).isEqualTo(SessionStore.FAILED);
        assertThat(run.messages()).extracting(SessionMessage::content)
                .allSatisfy(text -> assertThat(text).doesNotContain(FORMULA_A, FORMULA_B));
        verify(model, times(1)).stream(any(Prompt.class));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void redeploymentRemovesPriorFormulasAndIndirectAnswersFromTheNextRequest(boolean compact) {
        UUID environment = publish(BRANCH_A, retailSha);
        String session = sessions.createSession(agent.key(), environment);
        // 保留一轮与资产无关的聊天，随后产生一轮带工具的公式和一轮仅复用公式的结论。
        doReturn(reply(ORDINARY)).when(model).stream(any(Prompt.class));
        runner.execute(sessions.openTurn(session, SessionMessage.user(ORDINARY)), mock(AgentRunner.Listener.class));
        answerFromFiles();
        runner.execute(sessions.openTurn(session, SessionMessage.user(QUESTION)), mock(AgentRunner.Listener.class));
        doAnswer(call -> {
            Prompt request = call.getArgument(0);
            assertThat(request.getInstructions().toString()).contains(FORMULA_A);
            return reply(DERIVED);
        }).when(model).stream(any(Prompt.class));
        runner.execute(sessions.openTurn(session, SessionMessage.user(QUESTION)), mock(AgentRunner.Listener.class));

        if (compact) {
            // 用完整普通轮次填满默认窗口，让真实摘要经过持久化且覆盖旧部署和排版约定。
            String filler = ORDINARY.repeat(160);
            // 工具契约的长度会影响触发摘要的轮次，按请求用途模拟模型，只归纳输入中出现的事实。
            doAnswer(invocation -> {
                Prompt request = invocation.getArgument(0);
                if (!definitions(request).isEmpty()) return reply(filler);
                String source = request.getUserMessage().getText();
                String summary = ORDINARY + (source.contains(FORMULA_A) ? FORMULA_A : EMPTY)
                        + (source.contains(DERIVED) ? DERIVED : EMPTY);
                return reply(summary);
            }).when(model).stream(any(Prompt.class));
            for (int index = 0; index < 12; index++) {
                runner.execute(sessions.openTurn(session, SessionMessage.user(filler)), mock(AgentRunner.Listener.class));
            }
            runner.execute(sessions.openTurn(session, SessionMessage.user(QUESTION)), mock(AgentRunner.Listener.class));
        }
        // 同一环境改为另一部署。历史模型输入中仍有普通对话和原问题，但不能携带旧事实。
        String next = sessions.beginRun(session, QUESTION);
        if (compact) {
            SessionStore.Checkpoint checkpoint = sessions.context(next).checkpoint();
            assertThat(checkpoint.summary()).contains(FORMULA_A, ORDINARY);
            assertThat(checkpoint.assetBuildId()).isEqualTo(platform.source(environment).activeBuildId());
        }
        publish(environment, BRANCH_B, wholesaleSha);
        doAnswer(call -> {
            Prompt request = call.getArgument(0);
            assertThat(request.getInstructions().toString()).contains(ORDINARY).doesNotContain(FORMULA_A, DERIVED);
            return reply(ORDINARY);
        }).when(model).stream(any(Prompt.class));
        runner.execute(sessions.graphRun(next), mock(AgentRunner.Listener.class));
        assertThat(sessions.snapshot(session).runs().getLast().status()).isEqualTo(SessionStore.SUCCEEDED);
    }

    @Test
    void historicalEvidenceRequiresAvailablePlatformDeploymentBeforeTheFirstModelRequest() {
        // 平台无法确认部署时，缓存中的旧定义不能用来续答。
        UUID environment = publish(BRANCH_A, retailSha);
        String session = sessions.createSession(agent.key(), environment);
        answerFromFiles();
        runner.execute(sessions.openTurn(session, SessionMessage.user(QUESTION)), mock(AgentRunner.Listener.class));
        when(platform.activeBuild(environment)).thenThrow(new IllegalStateException("无法核实环境的生效构建"));
        clearInvocations(model);
        runner.execute(sessions.openTurn(session, SessionMessage.user(QUESTION)), mock(AgentRunner.Listener.class));
        assertThat(sessions.snapshot(session).runs().getLast().status()).isEqualTo(SessionStore.FAILED);
        verifyNoInteractions(model);
    }

    private UUID publish(String branch, String sha) {
        UUID environment = UUID.randomUUID();
        publish(environment, branch, sha);
        return environment;
    }

    private UUID publish(UUID environment, String branch, String sha) {
        // 平台只绑定环境和生效部署，目录和文件内容都必须来自真实提交。
        UUID build = UUID.randomUUID();
        when(platform.source(environment)).thenReturn(new Source(
                work.resolve(REMOTE).toString(), branch, sha, build));
        when(platform.activeBuild(environment)).thenReturn(build);
        return build;
    }

    private SessionStore.RunView ask(UUID environment) {
        // 运行任务以真实会话绑定启动，工具参数不包含环境或版本。
        String session = sessions.createSession(agent.key(), environment);
        runner.execute(sessions.openTurn(session, SessionMessage.user(QUESTION)), mock(AgentRunner.Listener.class));
        return sessions.snapshot(session).runs().getFirst();
    }

    private void answerFromFiles() {
        // 模型先浏览根目录，再用目录回执返回的路径选择下一步工具。
        when(model.stream(any(Prompt.class))).thenAnswer(call -> {
            Prompt request = call.getArgument(0);
            Message last = request.getInstructions().getLast();
            if (last instanceof org.springframework.ai.chat.messages.UserMessage) return requestTool(LIST_DIRECTORY, BROWSE);
            assertThat(last).isInstanceOf(org.springframework.ai.chat.messages.ToolResponseMessage.class);
            var result = lastResult(request);
            assertThat(result.isError()).as(resultText(result)).isFalse();
            JsonNode receipt = json.readTree(resultText(result));
            assertThat(receipt.path(NEXT).isNull()).isTrue();
            AssistantMessage.ToolCall previous = ((AssistantMessage) request.getInstructions().get(request.getInstructions().size() - 2)).getToolCalls().getFirst();
            if (LIST_DIRECTORY.equals(previous.name())) {
                assertThat(receipt.propertyNames()).containsExactlyInAnyOrder(ENTRIES, NEXT);
                boolean root = BROWSE.equals(previous.arguments());
                String type = root ? DIRECTORY : FILE;
                for (JsonNode entry : receipt.path(ENTRIES)) {
                    assertThat(entry.propertyNames()).containsExactlyInAnyOrder(PATH, TYPE);
                    if (type.equals(entry.path(TYPE).asString())) {
                        String arguments = json.writeValueAsString(Map.of(PATH, entry.path(PATH).asString()));
                        return requestTool(root ? LIST_DIRECTORY : READ_FILE, arguments);
                    }
                }
                throw new AssertionError(resultText(result));
            }

            // 确认读取的是刚才选定的文件，从原文提取公式形成回答。
            assertThat(previous.name()).isEqualTo(READ_FILE);
            assertThat(receipt.propertyNames()).containsExactlyInAnyOrder(PATH, CONTENT, NEXT);
            assertThat(receipt.path(PATH).asString()).isEqualTo(json.readTree(previous.arguments()).path(PATH).asString());
            Matcher expression = EXPRESSION.matcher(receipt.path(CONTENT).asString());
            assertThat(expression.find()).as(resultText(result)).isTrue();
            return reply(ANSWER + expression.group(1));
        });
    }

    private static Flux<ChatResponse> requestTool(String name, String arguments) {
        return toolReply(EMPTY, toolCall(UUID.randomUUID().toString(), name, arguments));
    }

    private static void assertFormula(SessionStore.RunView run, String expected, String other) {
        assertThat(run.status()).as(run.failure()).isEqualTo(SessionStore.SUCCEEDED);
        assertThat(run.messages().getLast().content()).isEqualTo(ANSWER + expected);
        // 历史保留两次目录调用及一次文件读取；只有读取回执含有当前环境的公式。
        assertThat(run.messages().stream().flatMap(message -> message.calls().stream()).map(SessionMessage.ToolCall::name))
                .containsExactly(LIST_DIRECTORY, LIST_DIRECTORY, READ_FILE);
        List<SessionMessage> receipts = run.messages().stream().filter(message -> SessionMessage.TOOL.equals(message.role())).toList();
        assertThat(receipts).hasSize(3).allSatisfy(message -> {
            assertThat(message.success()).isTrue();
            assertThat(message.content()).doesNotContain(other);
        });
        assertThat(receipts.get(0).content()).doesNotContain(expected);
        assertThat(receipts.get(1).content()).doesNotContain(expected);
        assertThat(receipts.get(2).content()).contains(expected);
    }

    private static String commitFormula(Path repository, String schema, String formula) throws Exception {
        Files.writeString(repository.resolve(schema), ASSET_YAML.formatted(formula));
        git(repository, "add", ".");
        git(repository, "-c", "user.name=Test", "-c", "user.email=test@example.invalid", "commit", "-m", COMMIT_MESSAGE);
        return git(repository, "rev-parse", "HEAD");
    }

    private static String git(Path repository, String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of("git", "-C", repository.toString()));
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor()).as(output).isZero();
        return output.strip();
    }
}
