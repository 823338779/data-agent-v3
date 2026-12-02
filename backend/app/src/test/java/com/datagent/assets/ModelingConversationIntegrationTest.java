package com.datagent.assets;

import com.datagent.agent.AgentRunner;
import com.datagent.model.*;
import com.datagent.session.ModelingTestFixture;
import java.nio.file.Files;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest
class ModelingConversationIntegrationTest extends ModelingTestFixture {
    @Autowired AgentRunner runner;
    @MockitoBean ModelClient model;
    @MockitoBean MetricPlatformClient platform;

    @Test void secondTurnExplainsNewMetricFromGitOnly() throws Exception {
        Message.ToolCall skill = new Message.ToolCall("skill","read_skill","{\"skill_name\":\"dbt-modeling\"}");
        Message.ToolCall read = new Message.ToolCall("read","read_file",json.writeValueAsString(Map.of("path",FILE)));
        when(model.complete(any(),any())).thenReturn(tool(skill),tool(create("edit",parent)),answer("完成"));
        runner.execute(sessions.graphRun(run),event->{});
        String sha=git.head(task);
        assertThat(sha).isNotEqualTo(parent);
        Files.move(root.resolve("objects"),root.resolve(UUID.randomUUID().toString()));
        run=sessions.beginRun(session,"它的分子分母和粒度是什么？");
        when(model.complete(any(),any())).thenReturn(tool(read),tool(new Message.ToolCall("model","read_file",
                json.writeValueAsString(Map.of("path","models/orders.yml","commitSha",sha))))).thenAnswer(invocation->{
            ModelClient.ModelRequest request=invocation.getArgument(0);
            assertThat(request.system()).contains("dbt-modeling","被引用指标","expr");
            assertThat(request.messages().toString()).contains("numerator: paid","denominator: ordered",FILE,sha,"order_date","expr: amount","expr: order_id");
            assertThat(request.tools().toString()).doesNotContain("search_assets");
            return answer("rate 引用 paid 和 ordered");
        });
        runner.execute(sessions.graphRun(run),event->{});
        assertThat(sessions.snapshot(session).runs()).allSatisfy(turn->assertThat(turn.status()).isEqualTo("SUCCEEDED"));
        // 在同一个任务分支人工调整分母；“刚才那个指标”必须重新读取当前版本。
        command(remote,"switch",task);
        Files.writeString(remote.resolve(FILE), Files.readString(remote.resolve(FILE)).replace("denominator: ordered","denominator: refunded_orders"));
        command(remote,"-c","user.name=Test","-c","user.email=t@invalid","commit","-am","人工调整分母");
        command(remote,"switch",MAIN);
        String manual = git.head(task);
        run = sessions.beginRun(session,"刚才的指标现在用什么分母？");
        reset(model);
        when(model.complete(any(),any())).thenReturn(tool(read)).thenAnswer(invocation -> {
            ModelClient.ModelRequest request = invocation.getArgument(0);
            Message latest = request.messages().getLast();
            assertThat(latest.content()).contains("denominator: refunded_orders", manual);
            return answer("最新分母为 refunded_orders");
        });
        runner.execute(sessions.graphRun(run),event->{});
        assertThat(sessions.snapshot(session).runs().getLast().status()).isEqualTo("SUCCEEDED");
        verifyNoInteractions(platform);
    }
    private static ModelClient.ModelReply tool(Message.ToolCall call) { return new ModelClient.ModelReply("",List.of(call)); }
    private static ModelClient.ModelReply answer(String text) { return new ModelClient.ModelReply(text,List.of()); }
}
