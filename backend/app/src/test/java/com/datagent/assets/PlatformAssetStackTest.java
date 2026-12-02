package com.datagent.assets;

import static org.mockito.Mockito.mock;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;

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
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** 真实平台与 dbt-service 固件，模型使用确定性的工具调用序列。 */
@SpringBootTest
@EnabledIfEnvironmentVariable(named = "AGENT_PLATFORM_STACK_TEST", matches = "1")
class PlatformAssetStackTest extends PostgresTest {
    private static final String TOKEN_ENV = "AGENT_PLATFORM_STACK_TOKEN";
    /** 真实服务联调由平台签发的静态凭据完成首次绑定。 */
    @Autowired PlatformBindingService bindings;
    private static final String ENV_A = "AGENT_STACK_ENV_A", ENV_B = "AGENT_STACK_ENV_B";
    private static final String SEARCH = "search_metrics", DEFINITION = "get_metric_definition";
    private static final String DIMENSIONS = "list_metric_dimensions", SOURCE = "read_resource_source";
    private static final String METRIC = "sales_total", ID = "resourceId", CALL_ID = "asset-stack";
    private static final String ITEMS = "items", KEYWORD = "keyword", METRICS = "metrics", CONTENT = "content";
    private static final String QUERY = "请解释销售额、可用维度和源文件";
    private static final String NET = "net_value", GROSS = "gross_value", REGION = "region", CHANNEL = "channel";

    @MockitoBean ChatModel model;
    @Autowired SessionStore sessions;
    @Autowired AgentDefinition agent;
    @Autowired AgentRunner runner;
    @Autowired ObjectMapper json;

    @BeforeEach void configureModel() {
        stubModelOptions(model);
    }

    @Test void queriesTwoDeployedEnvironmentsThroughPlatformMcp() {
        bindings.bind(System.getenv(TOKEN_ENV), 0);
        check(ENV_A, NET, REGION, GROSS);
        check(ENV_B, GROSS, CHANNEL, NET);
    }

    private void check(String environmentVariable, String measure, String dimension, String otherMeasure) {
        UUID environment = UUID.fromString(System.getenv(environmentVariable));
        String[] resource = new String[1];
        doAnswer(invocation -> {
            Prompt input = invocation.getArgument(0);
            Message last = input.getInstructions().getLast();
            if (last instanceof org.springframework.ai.chat.messages.UserMessage) return call(SEARCH, Map.of(KEYWORD, METRIC));
            var result = lastResult(input);
            assertThat(result.isError()).as(resultText(result)).isFalse();
            assertThat(resultText(result)).doesNotContain(environment.toString());
            JsonNode receipt = json.readTree(resultText(result));
            String previous = ((AssistantMessage) input.getInstructions().get(input.getInstructions().size() - 2)).getToolCalls().getFirst().name();
            return switch (previous) {
                case SEARCH -> {
                    resource[0] = receipt.path(ITEMS).get(0).path(ID).asString();
                    assertThat(resource[0]).endsWith(METRIC);
                    yield call(DEFINITION, Map.of(ID, resource[0]));
                }
                case DEFINITION -> {
                    assertThat(receipt.toString()).contains(measure).doesNotContain(otherMeasure);
                    yield call(DIMENSIONS, Map.of(METRICS, List.of(METRIC)));
                }
                case DIMENSIONS -> {
                    assertThat(receipt.toString()).contains(dimension);
                    yield call(SOURCE, Map.of(ID, resource[0]));
                }
                default -> {
                    String raw = receipt.path("source").path(CONTENT).asString();
                    assertThat(raw).contains(measure, METRIC, "shared_check").doesNotContain(otherMeasure);
                    yield reply(measure);
                }
            };
        }).when(model).stream(any(Prompt.class));
        String session = sessions.createSession(agent.key(), environment);
        runner.execute(sessions.openTurn(session, SessionMessage.user(QUERY)), mock(AgentRunner.Listener.class));
        SessionStore.RunView run = sessions.snapshot(session).runs().getLast();
        assertThat(run.status()).as(run.failure()).isEqualTo(SessionStore.SUCCEEDED);
        assertThat(run.messages().getLast().content()).isEqualTo(measure);
    }

    private Flux<ChatResponse> call(String tool, Map<String, Object> arguments) {
        return toolReply("", toolCall(CALL_ID, tool, json.writeValueAsString(arguments)));
    }
}
