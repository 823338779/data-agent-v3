package com.dataagent.app.knowledge;

import com.dataagent.model.knowledge.FeishuDocumentRef;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;

import static org.junit.jupiter.api.Assertions.*;

class FeishuDocumentClientTest {
    private final Map<String, HttpHandler> markdownResponses = new ConcurrentHashMap<>();
    private final AtomicInteger tokenCalls = new AtomicInteger();
    private final List<String> headers = new CopyOnWriteArrayList<>();
    private final List<String> forms = new CopyOnWriteArrayList<>();
    private int expires = 7200;
    private HttpServer server;
    private FeishuDocumentClient client;

    @BeforeEach
    void start() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/token", exchange -> {
            forms.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            String token = tokenCalls.incrementAndGet() == 1 ? "first" : "second";
            send(exchange, 200, "{\"access_token\":\"" + token + "\",\"expires_in\":" + expires + "}");
        });
        server.createContext("/open-apis/docs/v1/content", exchange -> {
            HttpHandler response = markdownResponses.get(exchange.getRequestURI().getRawQuery());
            if ("GET".equals(exchange.getRequestMethod()) && response != null) {
                response.handle(exchange);
            } else {
                send(exchange, 400, "{\"code\":2889904}");
            }
        });
        server.start();
        URI root = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        client = new FeishuDocumentClient("app", "p&ss", root.resolve("/token"), root, Clock.systemUTC(), Duration.ofSeconds(15));
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void resolvesSameDocx() {
        server.createContext("/open-apis/wiki/v2/spaces/get_node", exchange -> {
            String type = "token=w1".equals(exchange.getRequestURI().getRawQuery()) ? "docx" : "sheet";
            send(exchange, 200, "{\"code\":0,\"data\":{\"node\":{\"obj_type\":\"" + type + "\",\"obj_token\":\"xY2\"}}}");
        });
        FeishuDocumentRef direct = client.resolve("https://team.feishu.cn/docx/xY2?from=copy");
        FeishuDocumentRef wiki = client.resolve("https://team.feishu.cn/wiki/w1?share=token#heading");
        assertEquals("xY2", direct.documentId());
        assertEquals(direct.documentId(), wiki.documentId());
        assertEquals("https://team.feishu.cn/wiki/w1", wiki.url());
        assertThrows(FeishuReadException.class, () -> client.resolve("https://team.feishu.cn/wiki/w2"));
    }

    @Test
    void rejectsInvalidLinksBeforeCallingFeishu() {
        for (String link : List.of("http://feishu.cn/docx/x", "https://fakefeishu.cn/docx/x",
                "https://x.feishu.cn.invalid/docx/x", "https://foo@team.feishu.cn/docx/x",
                "https://feishu.cn:9999/wiki/x", "https://feishu.cn/wiki/x%2fy",
                "https://feishu.cn/sheets/x", "https://feishu.cn/docx/a/b", "not a url")) {
            assertThrows(FeishuReadException.class, () -> client.resolve(link), link);
        }
        assertEquals(0, tokenCalls.get());
    }

    @Test
    void readsMarkdownForResolvedWikiDocumentWithoutChangingFormatting() {
        server.createContext("/open-apis/wiki/v2/spaces/get_node", exchange ->
                send(exchange, 200, """
                        {"code":0,"data":{"node":{"obj_type":"docx","obj_token":"docA"}}}
                        """));
        String body = "# 指标\n\n## 交易额\n\n- **不含退款**\n\n| 名称 | 定义 |\n| --- | --- |\n| GMV | 金额 |\n\n```sql\nselect 1;\n```\n";
        markdown("docA", 200, text(body));
        FeishuDocumentRef ref = client.resolve("https://team.feishu.cn/wiki/wikiA");
        assertEquals(body, client.readMarkdown(ref.documentId()));
    }

    @Test
    void cachesAndRefreshesAppToken() {
        markdownResponses.put(query("d"), exchange -> {
            headers.add(exchange.getRequestHeaders().getFirst("Authorization"));
            send(exchange, 200, headers.size() == 2 ? "{\"code\":99991663}" : text("正文"));
        });
        assertEquals("正文", client.readMarkdown("d"));
        assertEquals("正文", client.readMarkdown("d"));
        assertEquals(List.of("Bearer first", "Bearer first", "Bearer second"), headers);
        assertEquals(2, tokenCalls.get());
        assertTrue(forms.get(0).contains("grant_type=client_credentials"));
        assertTrue(forms.get(0).contains("client_id=app"));
        assertTrue(forms.get(0).contains("client_secret=p%26ss"));
    }

    @Test
    void refreshesBeforeExpiryAndStopsAfterOneRetry() {
        expires = 10;
        markdown("ok", 200, text("ok"));
        markdown("invalid", 400, "{\"code\":99991663}");
        client.readMarkdown("ok");
        client.readMarkdown("ok");
        assertEquals(2, tokenCalls.get());
        assertThrows(FeishuReadException.class, () -> client.readMarkdown("invalid"));
        assertEquals(4, tokenCalls.get());
    }

    @Test
    void distinguishesMissingFromEmpty() {
        markdown("empty", 200, text(""));
        markdown("missing", 200, "{\"code\":0,\"data\":{}}");
        markdown("denied", 200, "{\"code\":99991672,\"msg\":\"private\"}");
        assertEquals("", client.readMarkdown("empty"));
        for (String id : List.of("missing", "denied", "302", "403", "404", "429", "500", "504")) {
            if (Character.isDigit(id.charAt(0))) {
                markdown(id, Integer.parseInt(id), "private");
            }
            FeishuReadException failure = assertThrows(FeishuReadException.class, () -> client.readMarkdown(id));
            assertFalse(failure.getMessage().contains("private"));
        }
        assertEquals(1, tokenCalls.get());
    }

    @Test
    void timesOutWhenTheResponseBodyStallsAfterHeaders() {
        CountDownLatch release = new CountDownLatch(1);
        markdownResponses.put(query("stalled"), exchange -> {
            try (exchange) {
                exchange.sendResponseHeaders(200, 0);
                exchange.getResponseBody().write('{');
                exchange.getResponseBody().flush();
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        });
        URI root = URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        FeishuDocumentClient fast = new FeishuDocumentClient("app", "secret", root.resolve("/token"), root,
                Clock.systemUTC(), Duration.ofMillis(600));
        try {
            assertTimeoutPreemptively(Duration.ofSeconds(3), () -> {
                FeishuReadException failure = assertThrows(FeishuReadException.class, () -> fast.readMarkdown("stalled"));
                assertEquals("FEISHU_UNAVAILABLE", failure.getCode());
            });
        } finally {
            release.countDown();
        }
    }

    @Test
    void identifiesDocumentAndCredentialErrors() {
        markdown("denied", 400, "{\"code\":99991676}");
        markdown("missing", 400, "{\"code\":2889914}");
        markdown("invalid", 400, "{\"code\":2889904}");
        markdown("expired", 400, "{\"code\":99991665}");
        assertEquals("FEISHU_FORBIDDEN", assertThrows(FeishuReadException.class, () -> client.readMarkdown("denied")).getCode());
        assertEquals("FEISHU_DOCUMENT_MISSING", assertThrows(FeishuReadException.class, () -> client.readMarkdown("missing")).getCode());
        assertEquals("FEISHU_INVALID_LINK", assertThrows(FeishuReadException.class, () -> client.readMarkdown("invalid")).getCode());
        assertThrows(FeishuReadException.class, () -> client.readMarkdown("expired"));
        assertEquals(2, tokenCalls.get());
    }

    @Test
    void distinguishesMissingWikiNodesFromDeniedOnes() {
        server.createContext("/open-apis/wiki/v2/spaces/get_node", exchange -> {
            String code = exchange.getRequestURI().getRawQuery().equals("token=private") ? "131006" : "131005";
            send(exchange, 400, "{\"code\":" + code + "}");
        });
        assertEquals("FEISHU_FORBIDDEN", assertThrows(FeishuReadException.class,
                () -> client.resolve("https://example.feishu.cn/wiki/private")).getCode());
        assertEquals("FEISHU_DOCUMENT_MISSING", assertThrows(FeishuReadException.class,
                () -> client.resolve("https://example.feishu.cn/wiki/removed")).getCode());
        markdown("removed", 403, "{\"code\":2889906}");
        markdown("limit", 500, "{\"code\":2889925}");
        assertEquals("FEISHU_DOCUMENT_MISSING", assertThrows(FeishuReadException.class, () -> client.readMarkdown("removed")).getCode());
        assertEquals("FEISHU_TOO_LONG", assertThrows(FeishuReadException.class, () -> client.readMarkdown("limit")).getCode());
    }

    @Test
    void checksLengthWithoutChangingContent() {
        String raw = "\n" + "文".repeat(199998) + "\n";
        markdown("limit", 200, text(raw));
        markdown("long", 200, text(raw + "a"));
        document("untitled", 200, "{\"code\":0,\"data\":{\"document\":{\"title\":\"\"}}}");
        document("t", 200, "{\"code\":0,\"data\":{\"document\":{\"title\":\"" + "题".repeat(201) + "\"}}}");
        assertEquals(raw, client.readMarkdown("limit"));
        assertThrows(FeishuReadException.class, () -> client.readMarkdown("long"));
        assertEquals("未命名飞书文档", client.readTitle("untitled"));
        assertEquals("题".repeat(200), client.readTitle("t"));
    }

    private String query(String documentId) {
        return "doc_token=" + documentId + "&doc_type=docx&content_type=markdown";
    }

    private void markdown(String documentId, int status, String json) {
        markdownResponses.put(query(documentId), exchange -> send(exchange, status, json));
    }

    private void document(String path, int status, String json) {
        server.createContext("/open-apis/docx/v1/documents/" + path, exchange -> send(exchange, status, json));
    }

    private String text(String value) {
        return "{\"code\":0,\"data\":{\"content\":" + JsonMapper.builder().build().writeValueAsString(value) + "}}";
    }

    private void send(HttpExchange exchange, int status, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        try (exchange) {
            exchange.getResponseBody().write(bytes);
        }
    }
}
