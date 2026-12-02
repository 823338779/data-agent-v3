package com.datagent.session;

import com.datagent.DataAgentApplication;
import com.datagent.persistence.SessionStore;
import com.datagent.persistence.SessionMessage;
import java.net.*;
import java.net.http.*;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.boot.web.server.servlet.context.ServletWebServerApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import tools.jackson.databind.ObjectMapper;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "agent.cluster.enabled=true")
class ClusterSessionIntegrationTest extends PostgresTest {
    @Autowired SessionStore store;
    @Autowired Environment env;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @LocalServerPort int port;
    static final String OWNER = "cluster-fixture", PASSWORD = "test-session-only", SESSION = "/api/auth/session",
            CSRF = "X-CSRF-TOKEN", URL = "http://localhost:", POST = "POST", GET = "GET";

    @Test void secondReplicaKeepsLiveRunAndLoginSurvivesReplicaSwitch() throws Exception {
        String id = store.createSession(OWNER, ENVIRONMENT_ID);
        String run = store.beginRun(id, OWNER);
        jdbc.update("INSERT INTO agent_account(account_id,username,password_hash) VALUES('owner',?,?) ON CONFLICT(account_id) DO UPDATE SET username=excluded.username,password_hash=excluded.password_hash",
                OWNER, new BCryptPasswordEncoder().encode(PASSWORD));
        HttpClient client = HttpClient.newBuilder().cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
        String csrf = token(client, port);
        assertThat(send(client, port, "/api/auth/login", POST, csrf, "username="+OWNER+"&password="+PASSWORD).statusCode()).isEqualTo(204);
        csrf = token(client, port);
        // 模拟 A 正在读取聊天消息；相同版本的 B 启动不应争抢业务表的排他 DDL 锁。
        try (var busy = jdbc.getDataSource().getConnection()) {
        busy.setAutoCommit(false);
        busy.createStatement().execute("LOCK TABLE agent_message IN ACCESS SHARE MODE");
        try (ServletWebServerApplicationContext replica = (ServletWebServerApplicationContext)
                new SpringApplicationBuilder(DataAgentApplication.class).run("--server.port=0", "--agent.cluster.enabled=true", "--spring.datasource.hikari.connection-init-sql=SET lock_timeout='2s'",
                "--spring.datasource.url="+env.getProperty("spring.datasource.url"),
                "--spring.datasource.username="+env.getProperty("spring.datasource.username"),
                "--spring.datasource.password="+env.getProperty("spring.datasource.password"))) {
            assertThat(replica.getBean(SessionStore.class).snapshot(id).activeRunId()).isEqualTo(run);
            int otherPort = replica.getWebServer().getPort();
            assertThat(send(client, otherPort,"/api/sessions",GET,csrf,"").statusCode()).isEqualTo(200);
            assertThat(send(client, otherPort,"/api/auth/logout",POST,csrf,"").statusCode()).isEqualTo(204);
            assertThat(send(client, port,"/api/sessions",GET,csrf,"").statusCode()).isEqualTo(401);
        }
        } finally { store.fail(run, OWNER); }
    }

    @Test void expiredRunReleasesOnlyItsSession() {
        String session = store.createSession(OWNER, ENVIRONMENT_ID);
        String old = store.beginRun(session, OWNER);
        jdbc.update("UPDATE agent_run SET lease_until=now()-interval '1 minute' WHERE id=?", old);
        store.recover();
        String next = store.beginRun(session, OWNER);
        assertThatThrownBy(() -> store.append(old, SessionMessage.user(OWNER))).isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> store.commitGraphReply(old, SessionMessage.assistant(OWNER, java.util.List.of()),
                null, null, java.util.UUID.randomUUID().toString())).isInstanceOf(IllegalStateException.class);
        assertThat(store.snapshot(session).activeRunId()).isEqualTo(next);
        store.fail(next, OWNER);
    }

    private String token(HttpClient client, int server) throws Exception {
        return json.readTree(send(client,server,SESSION,GET,"","").body()).path("csrfToken").asString();
    }

    private HttpResponse<String> send(HttpClient client,int server,String path,String method,String csrf,String body) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create(URL+server+path)).header(CSRF,csrf)
                .header("Content-Type","application/x-www-form-urlencoded")
                .method(method, HttpRequest.BodyPublishers.ofString(body)).build();
        return client.send(request,HttpResponse.BodyHandlers.ofString());
    }
}
