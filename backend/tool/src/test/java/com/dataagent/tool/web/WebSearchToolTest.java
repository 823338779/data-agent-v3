package com.dataagent.tool.web;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.dataagent.model.tool.ToolReceiptResult;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.model.ToolContext;

import static org.junit.jupiter.api.Assertions.*;

class WebSearchToolTest {

    private HttpServer server;
    private URI endpoint;
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicReference<JSONObject> received = new AtomicReference<>();
    private final AtomicReference<String> authorization = new AtomicReference<>();

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/search");
        server.start();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void sendsOnlySearchInputsAndReturnsCitableResultsThroughTheAgentTool() {
        reply(200, """
                {"results":[{"title":"官方文档","url":"https://example.org/docs","content":"摘要","raw_content":"不返回全文"}],
                 "answer":"不使用供应商生成的答案"}
                """);

        WebSearchTool tool = new WebSearchTool(WebSearchProvider.TAVILY, "fake-key", endpoint);
        ToolReceiptResult result = (ToolReceiptResult) tool.invoke(
                new ToolCall("call-1", "function", "web_search", "{\"query\":\"  dbt 官方文档  \"}"),
                new ToolContext(Map.of("internal-token", "must-not-leave")));
        String text = ((TextPart) result.receipt().content().get(0)).text();

        assertEquals("Bearer fake-key", authorization.get());
        assertEquals(Map.of("query", "dbt 官方文档", "max_results", 5, "search_depth", "basic",
                "include_answer", false, "include_raw_content", false, "auto_parameters", false), received.get());
        assertEquals("call-1", result.receipt().id());
        assertEquals(List.of(Map.of("title", "官方文档", "url", "https://example.org/docs", "snippet", "摘要")),
                JSON.parseObject(text).getJSONArray("results"));
    }

    @Test
    void anySearchUsesGeneralSearchAndMapsOnlyTheSummary() {
        reply("/v1/search", 200, """
                {"code":0,"data":{"results":[{"title":"公开文档","url":"https://example.org/docs",
                "snippet":"AnySearch 摘要","content":"正文不进入工具回执"}]}}
                """);

        WebSearchTool tool = new WebSearchTool(WebSearchProvider.ANYSEARCH, "any-test-key",
                endpoint.resolve("/v1/search"));
        String returned = tool.call("{\"query\":\"dbt 官方文档\",\"maxResults\":2}");

        assertEquals("web_search", tool.getToolDefinition().name());
        assertEquals("/v1/search", WebSearchProvider.ANYSEARCH.endpoint.getPath());
        assertEquals("api.anysearch.com", WebSearchProvider.ANYSEARCH.endpoint.getHost());
        assertEquals("Bearer any-test-key", authorization.get());
        assertEquals(Map.of("query", "dbt 官方文档", "max_results", 2), received.get());
        assertEquals(List.of(Map.of("title", "公开文档", "url", "https://example.org/docs",
                "snippet", "AnySearch 摘要")), JSON.parseObject(returned).getJSONArray("results"));
    }

    @Test
    void anySearchErrorIsNotAnEmptySearchOrARequestToAnotherProvider() {
        reply("/v1/search", 200, """
                {"code":10002,"message":"any-test-key","data":{"results":[]}}
                """);
        WebSearchTool tool = new WebSearchTool(WebSearchProvider.ANYSEARCH, "any-test-key",
                endpoint.resolve("/v1/search"));
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> tool.call("{\"query\":\"公开资料\"}"));
        assertTrue(failure.getMessage().contains("AnySearch"));
        assertFalse(failure.getMessage().contains("any-test-key"));
        assertEquals(1, calls.get());
    }

    @Test
    void distinguishesEmptyResultsFromErrorsWithoutEchoingProviderBodies() {
        reply(200, "{\"results\":[]}");
        WebSearchTool tool = new WebSearchTool(WebSearchProvider.TAVILY, "fake-key", endpoint);
        assertTrue(JSON.parseObject(tool.call("{\"query\":\"公开资料\",\"maxResults\":1}")).getJSONArray("results").isEmpty());
        assertEquals(1, received.get().getIntValue("max_results"));

        server.removeContext("/search");
        reply(429, "{\"debug\":\"fake-key\"}");
        IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> tool.call("{\"query\":\"公开资料\"}"));
        assertTrue(failure.getMessage().contains("429"));
        assertFalse(failure.getMessage().contains("fake-key"));

        server.removeContext("/search");
        reply(200, "{\"error\":\"malformed fake-key response\"}");
        IllegalStateException invalid = assertThrows(IllegalStateException.class,
                () -> tool.call("{\"query\":\"公开资料\"}"));
        assertFalse(invalid.getMessage().contains("fake-key"));
    }

    @Test
    void ignoresNonWebLinksAndBoundsReturnedResults() {
        reply(200, """
                {"results":[{"url":"javascript:example"},{"url":"https://example.org/first"},
                            {"url":"https://example.org/beyond-limit"}]}
                """);
        WebSearchTool tool = new WebSearchTool(WebSearchProvider.TAVILY, "fake-key", endpoint);
        assertEquals(List.of(Map.of("url", "https://example.org/first")),
                JSON.parseObject(tool.call("{\"query\":\"公开资料\",\"maxResults\":2}")).getJSONArray("results"));
    }

    @Test
    void rejectsInvalidArgumentsBeforeCallingProvider() {
        reply(200, "{\"results\":[]}");
        WebSearchTool tool = new WebSearchTool(WebSearchProvider.TAVILY, "fake-key", endpoint);
        for (String invalid : List.of("{}", "{\"query\":\"  \"}", "{\"query\":2}",
                "{\"query\":\"公开资料\",\"maxResults\":11}", "{\"query\":\"公开资料\",\"maxResults\":1.5}",
                "{\"query\":\"公开资料\",\"apiKey\":\"borrowed\"}")) {
            assertThrows(IllegalArgumentException.class, () -> tool.call(invalid));
        }
        assertNull(received.get());
    }

    private void reply(int status, String response) {
        reply("/search", status, response);
    }

    private void reply(String path, int status, String response) {
        server.createContext(path, exchange -> {
            calls.incrementAndGet();
            try (exchange) {
                if (!"POST".equals(exchange.getRequestMethod())) {
                    exchange.sendResponseHeaders(405, -1);
                    return;
                }
                authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
                received.set(JSON.parseObject(exchange.getRequestBody().readAllBytes()));
                byte[] result = response.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(status, result.length);
                exchange.getResponseBody().write(result);
            }
        });
    }
}
