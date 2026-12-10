package com.dataagent.app.agent;

import com.dataagent.model.persistence.CheckpointState;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.runtime.agent.ReactAgent;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import com.dataagent.model.persistence.RunStartContext;
import com.dataagent.runtime.persistence.Saver;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.reactivestreams.Subscription;
import reactor.core.Disposable;
import reactor.core.publisher.BaseSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AgentStreamingLifecycleTest {
    private static final AccountIdentity IDENTITY = new AccountIdentity(java.util.UUID.randomUUID());
    @Test
    void completesRunWhenClientLeavesBeforeReadingAnyEvents() {
        ChatModel model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenReturn(Flux.just(response("完整回答")));
        Saver saver = mock(Saver.class);
        new ReactAgent.Builder().model(model).saver(saver).build()
                .streamAdmitted(IDENTITY, "question", "session", Map.of(), null, newRun(), Runnable::run, Map.of())
                .subscribe(new BaseSubscriber<AgentEvent>() {
                    @Override
                    protected void hookOnSubscribe(Subscription subscription) {
                        cancel();
                    }
                });
        verify(saver, timeout(5000)).finishCompleted(same(IDENTITY), eq("run"), anyInt(), anyInt(), any(), any());
        verify(saver, never()).finishIncomplete(any(), any(), any(), any(), anyInt(), anyInt(), any());
    }

    @Test
    void disconnectDoesNotCancelAnActiveModelOrPreventSavingItsAnswer() throws InterruptedException {
        ChatModel model = mock(ChatModel.class);
        Saver saver = mock(Saver.class);
        CountDownLatch subscribed = new CountDownLatch(1);
        Sinks.One<ChatResponse> output = Sinks.one();
        when(model.stream(any(Prompt.class))).thenReturn(output.asMono().flux().doOnSubscribe(ignored -> subscribed.countDown()));
        Disposable stream = new ReactAgent.Builder().model(model).saver(saver).build()
                .streamAdmitted(IDENTITY, "question", "session", Map.of(), null, newRun(), Runnable::run, Map.of()).subscribe();
        try {
            assertThat(subscribed.await(5, TimeUnit.SECONDS)).isTrue();
        } finally {
            stream.dispose();
            output.tryEmitValue(response("late"));
        }
        ArgumentCaptor<AssistantMessage> saved = ArgumentCaptor.forClass(AssistantMessage.class);
        verify(saver, timeout(5000)).finishCompleted(same(IDENTITY), eq("run"), anyInt(), anyInt(), any(), saved.capture());
        assertThat(saved.getValue().getText()).isEqualTo("late");
        verify(saver, never()).finishIncomplete(any(), any(), any(), any(), anyInt(), anyInt(), any());
    }

    private static ChatResponse response(String text) {
        return new ChatResponse(List.of(new Generation(new AssistantMessage(text))));
    }

    private static RunStartContext newRun() {
        return new RunStartContext("run", CheckpointState.empty(), false);
    }
}
