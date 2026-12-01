package com.datagent.session;

import com.datagent.api.ModelingSessionService;
import com.datagent.model.Message;
import com.datagent.persistence.SessionStore;
import com.datagent.tool.execution.ToolExecution;
import com.datagent.tool.git.ModelingGitRepository;
import com.datagent.persistence.SessionStore.Binding;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import tools.jackson.databind.ObjectMapper;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest
class GitEditRecoveryIntegrationTest extends ModelingTestFixture {
    @Test void confirmedEditCanBeReadAndStaleWriterCannotOverwriteIt() {
        assertThat(invoke(create("first",parent)).success()).isTrue();
        String saved=git.head(task);
        assertThat(saved).isNotEqualTo(parent);
        assertThat(invoke(create("second",parent)).content()).contains("HEAD_CHANGED");
        assertThat(git.head(task)).isEqualTo(saved);
        assertThat(sessions.snapshot(session).modeling().lastConfirmedSha()).isEqualTo(saved);
    }
    @Test void networkFailureBeforePreparationLeavesNoWriteAndCanBeRetried() {
        doThrow(new IllegalStateException("远端暂时不可达")).doCallRealMethod().when(git).head(task);
        Message unavailable = invoke(create("before-read",parent));
        assertThat(unavailable.success()).isFalse();
        assertThat(sessions.snapshot(session).modeling().lastEdit()).isNull();
        assertThat(invoke(create("after-read",parent)).success()).isTrue();
    }

    @Test void recoverAfterAnotherCommit() throws Exception {
        // 模拟远端已保存，但接收成功回执前进程退出。
        doAnswer(call->{ call.callRealMethod(); throw new SimulatedCrash(); })
                .when(git).push(any(Binding.class),anyString(),anyString());
        assertThatThrownBy(()->invoke(create("lost",parent))).isInstanceOf(SimulatedCrash.class);
        String saved=git.head(task);
        assertThat(saved).isNotEqualTo(parent);
        sessions.fail(run,OWNER);
        command(remote,"switch",task);
        command(remote,"-c","user.name=Test","-c","user.email=t@invalid","commit","--allow-empty","-m","manual");
        command(remote,"switch",MAIN);
        // 去掉旧实例缓存，下一轮必须靠远端历史完成核对。
        Files.move(root.resolve("objects"),root.resolve(UUID.randomUUID().toString()));
        run=sessions.beginRun(session,MAIN);
        assertThat(invoke(create("retry",parent)).content()).contains("HEAD_CHANGED");
        assertThat(sessions.snapshot(session).modeling().lastConfirmedSha()).isEqualTo(saved);
    }
    @Test void terminalRunDoesNotResendUnsentCandidate() {
        doThrow(new SimulatedCrash()).when(git).push(any(Binding.class),anyString(),anyString());
        assertThatThrownBy(() -> invoke(create("stopped",parent))).isInstanceOf(SimulatedCrash.class);
        sessions.fail(run,OWNER);
        run=sessions.beginRun(session,MAIN);
        // 新请求提交已过期的候选；只进行核对，不重新送出旧任务。
        assertThat(invoke(create("new","0".repeat(40))).content()).contains("HEAD_CHANGED");
        assertThat(git.head(task)).isEqualTo(parent);
        assertThat(sessions.snapshot(session).modeling().lastEdit().state()).isEqualTo("NOT_SENT");
    }
    @Test void retryOriginalUnconfirmedCallReconcilesItsCommit() {
        Message.ToolCall call=create("uncertain",parent);
        int seq=sessions.append(run,Message.assistant("",List.of(call)));
        doAnswer(invocation -> {
            invocation.callRealMethod();
            doThrow(new IllegalStateException("offline")).doCallRealMethod().when(git).head(task);
            throw new IllegalStateException("ack lost");
        }).when(git).push(any(Binding.class),anyString(),anyString());
        assertThat(tools.invoke(run,seq,call,List.of(),0,()->{}).content()).contains("PUSH_UNCONFIRMED");
        assertThat(tools.invoke(run,seq,call,List.of(),0,()->{}).success()).isTrue();
        assertThat(sessions.snapshot(session).modeling().lastConfirmedSha()).isEqualTo(git.head(task));
    }
    @Test void staleNoopAndParallelCallsPreserveRemoteHistory() throws Exception {
        // 两个编辑都从相同父提交出发，比较推送只允许其中一个成为远端头。
        Message.ToolCall first = create("parallel-one",parent);
        Message.ToolCall second = create("parallel-two",parent);
        int seq = sessions.append(run,Message.assistant("",List.of(first,second)));
        // 生产运行器有序记录工具回执；从第二个作者推进引用以模拟并发。
        command(remote,"switch",task);
        command(remote,"-c","user.name=Test","-c","user.email=t@invalid","commit","--allow-empty","-m","concurrent");
        command(remote,"switch",MAIN);
        String manual = git.head(task);
        assertThat(tools.invoke(run,seq,first,List.of(),0,()->{}).content()).contains("HEAD_CHANGED",manual);
        assertThat(tools.invoke(run,seq,second,List.of(),0,()->{}).content()).contains("HEAD_CHANGED",manual);
        Message.ToolCall noop = new Message.ToolCall("noop",TOOL,json.writeValueAsString(Map.of("expectedSha",parent,
                "changes",List.of(Map.of("op","replace","path","models/orders.yml","oldText","version: 2","newText","version: 2")))));
        assertThat(invoke(noop).content()).contains("HEAD_CHANGED",manual);
        assertThat(git.head(task)).isEqualTo(manual);
    }

    @Test void terminalRecoveryWaitsForInFlightPushAndKeepsOriginalReceipt() throws Exception {
        // 暂停在远端接受之前，模拟原运行结束且另一副本已经开始下一轮。
        var started = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        doAnswer(call -> {
            started.countDown();
            if (!release.await(20, java.util.concurrent.TimeUnit.SECONDS)) throw new AssertionError("未放行推送");
            return call.callRealMethod();
        }).when(git).push(any(Binding.class), anyString(), anyString());
        String originalRun = run;
        var first = create("in-flight", parent);
        int seq = sessions.append(run, Message.assistant("", List.of(first)));
        var writer = java.util.concurrent.CompletableFuture.runAsync(() ->
                tools.invoke(originalRun, seq, first, List.of(), 0, () -> {}));
        try {
            assertThat(started.await(20, java.util.concurrent.TimeUnit.SECONDS)).isTrue();
            sessions.fail(run, OWNER);
            run = sessions.beginRun(session, MAIN);
            assertThat(invoke(create("later", parent)).content()).contains("PUSH_UNCONFIRMED");
        } finally { release.countDown(); }
        writer.handle((ignored, closedRun) -> null).join();
        String delivered = git.head(task);
        assertThat(delivered).isNotEqualTo(parent);
        Message.ToolCall follow = new Message.ToolCall("follow", TOOL, json.writeValueAsString(Map.of(
                "expectedSha", delivered, "changes", List.of(Map.of("op","create","path","models/notes.yml","content","version: 2")))));
        assertThat(invoke(follow).success()).isTrue();
        assertThat(json.valueToTree(sessions.snapshot(session).modeling()).path("receipts").toString())
                .contains(originalRun, first.id(), delivered, follow.id());
    }

    @org.springframework.beans.factory.annotation.Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

    @Test void newRequestedChangeCanWinAfterSenderProcessDisappears() {
        String old = leaveUnconfirmedSend();
        doCallRealMethod().when(git).push(any(Binding.class),anyString(),anyString());
        assertThat(invoke(create("new-request",parent)).success()).isTrue();
        String confirmed = git.head(task);
        assertThat(confirmed).isNotEqualTo(old).isNotEqualTo(parent);
        assertThat(sessions.snapshot(session).modeling().receipts()).extracting(SessionStore.LastEdit::state)
                .containsExactly("NOT_SENT","PUSHED");
    }

    @Test void delayedSenderCanWinAgainstNewRequestedChange() {
        String old = leaveUnconfirmedSend();
        // 在新请求真正发送时，模拟已终结的原请求迟到并首先更新远端。
        doAnswer(call -> {
            doCallRealMethod().when(git).push(any(Binding.class),anyString(),anyString());
            git.push(call.getArgument(0),parent,old);
            return call.callRealMethod();
        }).when(git).push(any(Binding.class),anyString(),anyString());
        assertThat(invoke(create("new-request",parent)).content()).contains("HEAD_CHANGED",old);
        assertThat(sessions.snapshot(session).modeling().lastConfirmedSha()).isEqualTo(old);
        assertThat(sessions.snapshot(session).modeling().receipts()).extracting(SessionStore.LastEdit::state)
                .containsExactly("PUSHED","HEAD_CHANGED");
    }

    private String leaveUnconfirmedSend() {
        doThrow(new SimulatedCrash()).when(git).push(any(Binding.class),anyString(),anyString());
        assertThatThrownBy(() -> invoke(create("orphan",parent))).isInstanceOf(SimulatedCrash.class);
        String old = sessions.snapshot(session).modeling().lastEdit().commitSha();
        // 恢复进程被强杀后真实持久化的状态：发送已登记，没有 finally 清理。
        jdbc.update("UPDATE agent_git_edit SET active_sends=1,send_until=clock_timestamp()-interval '1 minute' WHERE run_id=?",run);
        sessions.fail(run, OWNER);
        run = sessions.beginRun(session, MAIN);
        return old;
    }

    static class SimulatedCrash extends Error {}
}
