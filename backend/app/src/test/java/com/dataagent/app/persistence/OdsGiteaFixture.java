package com.dataagent.app.persistence;

import static java.nio.charset.StandardCharsets.UTF_8;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class OdsGiteaFixture implements AutoCloseable {
    private static final String ROOT = "/api/v1/repos/org/repo/";
    static final String BASE = "b".repeat(40);
    private final JsonMapper json = JsonMapper.builder().build();
    private final HttpServer server;
    private final AtomicInteger commits = new AtomicInteger();
    private final Map<String, String> files = new ConcurrentHashMap<>();

    OdsGiteaFixture(String source) throws IOException {
        files.put("dbt_project.yml", "name: fixture\nversion: '1.0'\nmodel-paths: ['.']\n");
        if (source != null) files.put("sources.yml", source);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(ROOT, this::handle);
        server.start();
    }

    private void handle(HttpExchange request) throws IOException {
        String path = request.getRequestURI().getPath().substring(ROOT.length());
        if (path.equals("branches")) {
            if (!"token picker-token".equals(request.getRequestHeaders().getFirst("Authorization"))) {
                reply(request, 403, Map.of());
            } else if ("GET".equals(request.getRequestMethod())) {
                reply(request, 200, List.of(Map.of("name", "main"), Map.of("name", "dbt-dev")));
            } else {
                JsonNode body = json.readTree(request.getRequestBody());
                String name = body.get("new_branch_name").asString();
                if (!"dbt-dev".equals(body.get("old_ref_name").asString())) reply(request, 404, Map.of());
                else if ("main".equals(name)) reply(request, 409, Map.of());
                else reply(request, 201, Map.of("name", name));
            }
            return;
        }
        if ("GET".equals(request.getRequestMethod())) {
            if (path.equals("branches/dbt-dev")) {
                reply(request, 200, Map.of("commit", Map.of("id", BASE)));
                return;
            }
            if (path.equals("git/trees/" + BASE)) {
                List<Map<String, String>> tree = files.keySet().stream()
                        .map(name -> Map.of("mode", "100644", "path", name, "sha", BASE)).toList();
                reply(request, 200, Map.of("truncated", false, "tree", tree));
                return;
            }
            if (path.startsWith("raw/") && files.containsKey(path.substring(4))) {
                send(request, 200, files.get(path.substring(4)).getBytes(UTF_8));
                return;
            }
        }
        if ("POST".equals(request.getRequestMethod()) && path.equals("contents")) {
            JsonNode body = json.readTree(request.getRequestBody());
            if (body.get("branch").asString().equals("dbt-dev")) {
                for (JsonNode change : body.get("files")) {
                    byte[] bytes = Base64.getDecoder().decode(change.get("content").asString());
                    files.put(change.get("path").asString(), new String(bytes, UTF_8));
                }
                commits.incrementAndGet();
                reply(request, 201, Map.of("commit", Map.of("sha", "a".repeat(40), "html_url", "https://git.example.invalid/commit")));
                return;
            }
        }
        reply(request, 404, Map.of());
    }

    private void reply(HttpExchange exchange, int status, Object body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        send(exchange, status, json.writeValueAsBytes(body));
    }

    private void send(HttpExchange exchange, int status, byte[] body) throws IOException {
        try (exchange) {
            exchange.sendResponseHeaders(status, body.length);
            exchange.getResponseBody().write(body);
        }
    }

    String apiUrl() {
        return "http://127.0.0.1:" + server.getAddress().getPort() + "/api/v1";
    }

    int commitCount() {
        return commits.get();
    }

    Map<String, String> committedFiles() {
        return Map.copyOf(files);
    }

    @Override public void close() {
        server.stop(0);
    }
}
