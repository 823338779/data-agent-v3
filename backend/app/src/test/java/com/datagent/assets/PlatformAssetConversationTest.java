package com.datagent.assets;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.datagent.agent.AgentDefinition;
import com.datagent.agent.AgentRunner;
import com.datagent.model.Message;
import com.datagent.model.ModelClient;
import com.datagent.persistence.SessionStore;
import com.datagent.session.PostgresTest;
import com.datagent.tool.ToolRegistry;
import com.datagent.tool.asset.PlatformAssetTool;
import com.datagent.tool.git.GitRepositoryFiles.BuildVersion;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

@SpringBootTest
class PlatformAssetConversationTest extends PostgresTest {
    private static final String SOURCE = "read_resource_source", SEARCH = "search_metrics";
    private static final String ENV = "environmentId", EXPECTED = "expectedBuildId", BUILD = "buildId", SCOPE = "scope";
    private static final String ID = "resourceId", METRIC = "metric.demo.sales", KEYWORD = "sales";
    private static final String QUERY = "keyword", CURSOR = "cursor", NEXT = "nextCursor";
    private static final String RAW_CURSOR = "remote-platform-cursor", NEXT_ARGS = "{\"keyword\":\"sales\",\"cursor\":\"%s\"}";
    private static final String QUESTION = "销售额怎么算？", OLD = "旧口径的原始表达式", NEW = "新版本销售额";
    private static final String SOURCE_ARGS = "{\"resourceId\":\"metric.demo.sales\"}";
    /** Spring 使用真实运行时、工具注册与 PostgreSQL，调用端口返回可控部署。 */
    @MockitoBean MetricPlatformClient platform;
    @MockitoBean ModelClient model;
    @Autowired SessionStore sessions;
    @Autowired AgentDefinition agent;
    @Autowired AgentRunner runner;
    @Autowired ObjectMapper json;
    @Autowired ToolRegistry tools;

    @Test void firstExactReadUsesBoundEnvironmentWithoutGit() {
        UUID build = UUID.randomUUID();
        when(platform.activeBuild(ENVIRONMENT_ID)).thenReturn(build);
        Map<String, Object> arguments = Map.of(ENV, ENVIRONMENT_ID.toString(), EXPECTED, build.toString(), ID, METRIC);
        when(platform.call(SOURCE, arguments)).thenReturn(source(build, OLD));
        when(model.complete(any(), any())).thenReturn(request(SOURCE, SOURCE_ARGS)).thenAnswer(call -> {
            ModelClient.ModelRequest input = call.getArgument(0);
            assertThat(input.messages().toString()).contains(OLD).doesNotContain(ENVIRONMENT_ID.toString(), build.toString());
            return new ModelClient.ModelReply(OLD, List.of());
        });

        String session = sessions.createSession(agent.key(), ENVIRONMENT_ID);
        runner.execute(sessions.openTurn(session, Message.user(QUESTION)), event -> {});
        assertThat(sessions.snapshot(session).runs().getLast().status()).isEqualTo(SessionStore.SUCCEEDED);
        InOrder ordered = inOrder(platform);
        ordered.verify(platform).activeBuild(ENVIRONMENT_ID);
        ordered.verify(platform).call(SOURCE, arguments);
        ordered.verify(platform).activeBuild(ENVIRONMENT_ID);
        verify(platform, never()).source(any());
    }

    @Test void deploymentSwitchAfterSourceStopsTheNextModelRequest() {
        UUID oldBuild = UUID.randomUUID(), newBuild = UUID.randomUUID();
        when(platform.activeBuild(ENVIRONMENT_ID)).thenReturn(oldBuild, newBuild);
        when(platform.call(eq(SOURCE), anyMap())).thenReturn(source(oldBuild, OLD));
        when(model.complete(any(), any())).thenReturn(request(SOURCE, SOURCE_ARGS));

        String session = sessions.createSession(agent.key(), ENVIRONMENT_ID);
        runner.execute(sessions.openTurn(session, Message.user(QUESTION)), event -> {});
        SessionStore.RunView failed = sessions.snapshot(session).runs().getLast();
        assertThat(failed.status()).isEqualTo(SessionStore.FAILED);
        assertThat(failed.failure()).contains("重新部署");
        verify(model).complete(any(), any());
    }

    @Test void publishesAssetFiltersAndDimensionNameInModelSchema() {
        JsonNode filters = json.valueToTree(tools.find("search_assets").schema());
        assertThat(filters.at("/properties/assetTypes/items/enum").toString()).contains("METRIC", "DIMENSION", "DATASET");
        assertThat(filters.at("/properties/access/enum").toString()).contains("ALL", "QUERYABLE");
        JsonNode dimensions = json.valueToTree(tools.find("list_metric_dimensions").schema());
        assertThat(dimensions.at("/properties/metrics/description").asString()).contains("queryName");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "  "})
    void blankCatalogCursorFetchesFirstPage(String blank) {
        // 重放模型的首次指标列表调用，平台应收到筛选条件并直接选择当前部署。
        String catalog = "search_assets";
        Map<String, Object> filters = Map.of("assetTypes", List.of("METRIC"), "access", "ALL");
        ObjectNode arguments = json.valueToTree(filters);
        arguments.put(CURSOR, blank);
        var upstream = new HashMap<>(filters);
        upstream.put(ENV, ENVIRONMENT_ID.toString());
        ObjectNode page = json.createObjectNode().putNull(NEXT);
        page.set("items", json.createArrayNode());
        page.set(SCOPE, json.valueToTree(scope(UUID.randomUUID())));
        when(platform.call(catalog, upstream)).thenReturn(page);

        var context = new PlatformAssetTool.Scope("first", ENVIRONMENT_ID, new BuildVersion());
        Message result = tools.prepare(new Message.ToolCall("search", catalog, arguments.toString()),
                context, List.of(), () -> {}).get();
        assertThat(result.success()).as(result.content()).isTrue();
        // 长维度清单可能被投影为前缀预览，分页状态必须出现在业务列表之前。
        assertThat(result.content()).containsSubsequence("已到末页", NEXT, "items");
        assertThat(result.content()).containsSubsequence("环境目录包含未授权资产", "items");
        verify(platform).call(catalog, upstream);
        verify(platform, never()).activeBuild(any());
    }

    @ParameterizedTest
    @CsvSource({
            "我有哪些维度？,QUERYABLE", "帮我查询一下现在我有哪些维度？,QUERYABLE",
            "这个环境有哪些维度？,ALL", "我有哪些维度？另外列出环境的全部维度。,ALL"})
    void usesScopeOfCurrentDimensionQuestion(String question, String expectedAccess) {
        // 复现模型为个人清单误传 ALL；环境清单和明确的补充仍可以查询 ALL。
        String catalog = "search_assets";
        var args = Map.of("assetTypes", List.of("DIMENSION"), "access", "ALL");
        var upstream = Map.of(ENV, ENVIRONMENT_ID.toString(), "assetTypes", List.of("DIMENSION"), "access", expectedAccess);
        ObjectNode page = json.createObjectNode().putNull(NEXT);
        page.set("items", json.createArrayNode());
        page.set(SCOPE, json.valueToTree(scope(UUID.randomUUID())));
        when(platform.call(catalog, upstream)).thenReturn(page);
        var context = new PlatformAssetTool.Scope("test", ENVIRONMENT_ID, new BuildVersion());
        var history = List.of(Message.user("[历史任务] 我有哪些维度？"), Message.user("[本轮任务] 我有哪些维度？"),
                Message.user("[本轮补充] " + question));
        Message result = tools.prepare(new Message.ToolCall("search", catalog, json.writeValueAsString(args)),
                context, history, () -> {}).get();
        assertThat(result.success()).isTrue();
        assertThat(json.readTree(result.content()).path("access").asString()).isEqualTo(expectedAccess);
        verify(platform).call(catalog, upstream);
    }

    @Test void cursorIsBoundToTheOriginalSearchAndBuild() {
        UUID build = UUID.randomUUID();
        PlatformAssetTool.Scope original = new PlatformAssetTool.Scope("first", ENVIRONMENT_ID, new BuildVersion());
        when(platform.call(SEARCH, Map.of(ENV, ENVIRONMENT_ID.toString(), QUERY, KEYWORD)))
                .thenReturn(json.valueToTree(Map.of(SCOPE, scope(build), "items", List.of(), NEXT, RAW_CURSOR)));

        Message first = search(original, "{\"keyword\":\"sales\"}");
        assertThat(first.success()).isTrue();
        String cursor = json.readTree(first.content()).path(NEXT).asString();
        assertThat(cursor).isNotBlank().isNotEqualTo(RAW_CURSOR);
        String args = NEXT_ARGS.formatted(cursor);
        PlatformAssetTool.Scope anotherSession = new PlatformAssetTool.Scope("second", ENVIRONMENT_ID, new BuildVersion());
        when(platform.activeBuild(ENVIRONMENT_ID)).thenReturn(build);
        assertThat(search(anotherSession, args).success()).isFalse();
        assertThat(search(original, args.replace("sales", "other")).success()).isFalse();
        when(platform.activeBuild(ENVIRONMENT_ID)).thenReturn(UUID.randomUUID());
        assertThat(search(new PlatformAssetTool.Scope("first", ENVIRONMENT_ID, new BuildVersion()), args).success()).isFalse();

        Map<String, Object> next = Map.of(ENV, ENVIRONMENT_ID.toString(), EXPECTED, build.toString(), QUERY, KEYWORD, CURSOR, RAW_CURSOR);
        ObjectNode finalPage = json.createObjectNode().putNull(NEXT);
        finalPage.set(SCOPE, json.valueToTree(scope(build)));
        finalPage.set("items", json.createArrayNode());
        when(platform.call(SEARCH, next)).thenReturn(finalPage);
        assertThat(search(original, args).success()).isTrue();
        verify(platform).call(SEARCH, next);
    }

    @Test void deploymentSwitchStopsReuseOfAssetEvidence() {
        UUID oldBuild = UUID.randomUUID(), newBuild = UUID.randomUUID();
        when(platform.activeBuild(ENVIRONMENT_ID)).thenReturn(oldBuild);
        when(platform.call(eq(SOURCE), anyMap())).thenReturn(source(oldBuild, OLD));
        when(model.complete(any(), any())).thenReturn(request(SOURCE, SOURCE_ARGS), new ModelClient.ModelReply(OLD, List.of()));
        String session = sessions.createSession(agent.key(), ENVIRONMENT_ID);
        runner.execute(sessions.openTurn(session, Message.user(QUESTION)), event -> {});
        assertThat(sessions.snapshot(session).runs().getLast().status()).isEqualTo(SessionStore.SUCCEEDED);

        // 后续模型请求不复用同会话中旧部署的工具原文和根据它形成的回答。
        when(platform.activeBuild(ENVIRONMENT_ID)).thenReturn(newBuild);
        doAnswer(call -> {
            ModelClient.ModelRequest input = call.getArgument(0);
            assertThat(input.messages().toString()).contains(QUESTION).doesNotContain(OLD);
            return new ModelClient.ModelReply(NEW, List.of());
        }).when(model).complete(any(), any());
        runner.execute(sessions.openTurn(session, Message.user(QUESTION)), event -> {});
        assertThat(sessions.snapshot(session).runs().getLast().status()).isEqualTo(SessionStore.SUCCEEDED);
    }

    private Message search(PlatformAssetTool.Scope scope, String args) {
        return tools.prepare(new Message.ToolCall("search", SEARCH, args), scope, List.of(), () -> {}).get();
    }

    private Map<String, Object> scope(UUID build) {
        return Map.of(ENV, ENVIRONMENT_ID, BUILD, build);
    }

    private JsonNode source(UUID build, String content) {
        return json.valueToTree(Map.of(SCOPE, scope(build), ID, METRIC, "source",
                json.createObjectNode().put("path", "models/metrics.yml").put("content", content).putNull("nextOffset")));
    }

    private static ModelClient.ModelReply request(String name, String args) {
        return new ModelClient.ModelReply("", List.of(new Message.ToolCall("call", name, args)));
    }
}
