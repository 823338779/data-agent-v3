package com.datagent.assets;

import com.datagent.agent.AgentRunner;
import static com.datagent.support.ChatModelFixture.*;
import com.datagent.persistence.SessionMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;
import com.datagent.session.ModelingTestFixture;
import java.nio.file.Files;
import java.util.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest
class ModelingConversationIntegrationTest extends ModelingTestFixture {
    @Autowired AgentRunner runner;
    @MockitoBean ChatModel model;
    @MockitoBean MetricPlatformClient platform;

    @BeforeEach void configureModel() {
        stubModelOptions(model);
    }

    @Test void secondTurnExplainsNewMetricFromGitOnly() throws Exception {
        SessionMessage.ToolCall skill = new SessionMessage.ToolCall("skill","read_skill","{\"skill_name\":\"dbt-modeling\"}");
        SessionMessage.ToolCall read = new SessionMessage.ToolCall("read","read_file",json.writeValueAsString(Map.of("path",FILE)));
        when(model.stream(any(Prompt.class))).thenReturn(tool(skill),tool(create("edit",parent)),reply("完成"));
        runner.execute(sessions.graphRun(run), mock(AgentRunner.Listener.class));
        String sha=git.head(task);
        assertThat(sha).isNotEqualTo(parent);
        Files.move(root.resolve("objects"),root.resolve(UUID.randomUUID().toString()));
        run=sessions.beginRun(session,"它的分子分母和粒度是什么？");
        when(model.stream(any(Prompt.class))).thenReturn(tool(read),tool(new SessionMessage.ToolCall("model","read_file",
                json.writeValueAsString(Map.of("path","models/orders.yml","commitSha",sha))))).thenAnswer(invocation->{
            Prompt request=invocation.getArgument(0);
            assertThat(request.getSystemMessage().getText()).contains("dbt-modeling","被引用指标","expr");
            assertThat(request.getInstructions().toString()).contains("numerator: paid","denominator: ordered",FILE,sha,"order_date","expr: amount","expr: order_id");
            assertThat(definitions(request).toString()).doesNotContain("search_assets");
            return reply("rate 引用 paid 和 ordered");
        });
        runner.execute(sessions.graphRun(run), mock(AgentRunner.Listener.class));
        assertThat(sessions.snapshot(session).runs()).allSatisfy(turn->assertThat(turn.status()).isEqualTo("SUCCEEDED"));
        // 在同一个任务分支人工调整分母；“刚才那个指标”必须重新读取当前版本。
        command(remote,"switch",task);
        Files.writeString(remote.resolve(FILE), Files.readString(remote.resolve(FILE)).replace("denominator: ordered","denominator: refunded_orders"));
        command(remote,"-c","user.name=Test","-c","user.email=t@invalid","commit","-am","人工调整分母");
        command(remote,"switch",MAIN);
        String manual = git.head(task);
        run = sessions.beginRun(session,"刚才的指标现在用什么分母？");
        reset(model);
        stubModelOptions(model);
        when(model.stream(any(Prompt.class))).thenReturn(tool(read)).thenAnswer(invocation -> {
            Prompt request = invocation.getArgument(0);
            var latest = lastResult(request);
            assertThat(resultText(latest)).contains("denominator: refunded_orders", manual);
            return reply("最新分母为 refunded_orders");
        });
        runner.execute(sessions.graphRun(run), mock(AgentRunner.Listener.class));
        assertThat(sessions.snapshot(session).runs().getLast().status()).isEqualTo("SUCCEEDED");
        verifyNoInteractions(platform);
    }
    private static Flux<ChatResponse> tool(SessionMessage.ToolCall call) { return toolReply("", toolCall(call.id(), call.name(), call.arguments())); }
}
