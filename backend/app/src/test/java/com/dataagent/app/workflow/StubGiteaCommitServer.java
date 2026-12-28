package com.dataagent.app.workflow;

import com.alibaba.fastjson2.JSON;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

final class StubGiteaCommitServer implements AutoCloseable {
    static final String BASE_SHA = "1111111111111111111111111111111111111111";
    static final String COMMIT_SHA = "2222222222222222222222222222222222222222";
    static final String DIR_SHA = "3333333333333333333333333333333333333333";
    static final String BLOB_SHA = "4444444444444444444444444444444444444444";

    private final HttpServer server;
    private final AtomicInteger branchLookups = new AtomicInteger();
    private volatile String expectedCommitMessage = "";

    StubGiteaCommitServer() throws IOException {
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        this.server.createContext("/api/v1/repos/org/repo/contents", this::handleCommitPost);
        this.server.createContext("/api/v1/repos/org/repo/branches/main", exchange ->
                respond(exchange, 200, "application/json", "{\"commit\":{\"id\":\"" + BASE_SHA + "\"}}"));
        this.server.createContext("/api/v1/repos/org/repo/branches/archive", exchange ->
                respond(exchange, 200, "application/json", "{\"commit\":{\"id\":\"" + COMMIT_SHA + "\"}}"));
        this.server.createContext("/api/v1/repos/org/repo/branches/dbt-dev", this::handleBranch);
        this.server.createContext("/api/v1/repos/org/repo/commits", this::handleCommits);
        this.server.createContext("/api/v1/repos/org/repo/git/trees", this::handleTrees);
        this.server.createContext("/api/v1/repos/org/repo/raw", this::handleRaw);
        this.server.start();
    }

    String apiUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1";
    }

    private void handleCommitPost(HttpExchange exchange) throws IOException {
        String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        this.expectedCommitMessage = JSON.parseObject(body).getString("message");
        respond(exchange, 500, "application/json", "{\"message\":\"upstream timeout\"}");
    }

    private void handleBranch(HttpExchange exchange) throws IOException {
        if (branchLookups.incrementAndGet() == 1) {
            respond(exchange, 500, "application/json", "{\"message\":\"still unavailable\"}");
            return;
        }
        respond(exchange, 200, "application/json",
                JSON.toJSONString(Map.of("commit", Map.of("id", COMMIT_SHA))));
    }

    private void handleCommits(HttpExchange exchange) throws IOException {
        String json = JSON.toJSONString(List.of(Map.of(
                "sha", COMMIT_SHA,
                "html_url", "https://git.local/org/repo/commit/" + COMMIT_SHA,
                "commit", Map.of("message", expectedCommitMessage),
                "parents", List.of(Map.of("sha", BASE_SHA)))));
        respond(exchange, 200, "application/json", json);
    }

    private void handleTrees(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        if (path.endsWith("/" + BASE_SHA)) {
            respond(exchange, 200, "application/json", "{\"tree\":null,\"total_count\":0,\"truncated\":false}");
            return;
        }
        if (path.endsWith("/" + DIR_SHA)) {
            String json = JSON.toJSONString(Map.of("tree", List.of(
                    Map.of("path", "orders.sql", "mode", "100644", "sha", BLOB_SHA))));
            respond(exchange, 200, "application/json", json);
            return;
        }
        String json = JSON.toJSONString(Map.of("tree", List.of(
                Map.of("path", "models", "mode", "040000", "sha", DIR_SHA))));
        respond(exchange, 200, "application/json", json);
    }

    private void handleRaw(HttpExchange exchange) throws IOException {
        respond(exchange, 200, "application/octet-stream", "select 1");
    }

    private static void respond(HttpExchange exchange, int status, String contentType, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
