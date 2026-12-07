package com.dataagent.app.persistence;

import com.dataagent.model.persistence.CheckpointState;

import com.dataagent.app.PostgresSaver;
import com.dataagent.model.account.AccountFailure;
import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.persistence.ConversationSummary;
import com.dataagent.runtime.persistence.Saver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.context.ConfigurableApplicationContext;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ConversationRenameIT {
    @RegisterExtension
    final PostgresTestDatabase database = new PostgresTestDatabase();

    @Test
    void ownerCanRenameWithoutChangingHistoryOrCheckpointAcrossRestart() {
        AccountIdentity owner = new AccountIdentity(PostgresTestDatabase.ADMIN);
        String sessionId = "renamed-session";
        Instant before;
        try (ConfigurableApplicationContext app = database.startApp()) {
            Saver saver = app.getBean(PostgresSaver.class);
            String runId = saver.begin(owner, sessionId, new UserMessage("第一问"), null, true).getRunId();
            saver.finishCompleted(owner, runId, 1, 1, CheckpointState.fromLegacy(Map.of("messages", List.of())), new AssistantMessage("第一答"));
            before = saver.recent(owner).get(0).getUpdatedAt();
            assertThatThrownBy(() -> saver.rename(new AccountIdentity(UUID.randomUUID()), sessionId, "无权修改"))
                    .isInstanceOf(AccountFailure.class).hasMessage("会话不存在");
            assertThatThrownBy(() -> saver.rename(owner, "missing", "不创建新会话"))
                    .isInstanceOf(AccountFailure.class).hasMessage("会话不存在");
            assertThat(saver.recent(owner)).extracting(ConversationSummary::getTitle).containsExactly("第一问");
            saver.rename(owner, sessionId, "销售周报");
        }
        try (ConfigurableApplicationContext app = database.startApp()) {
            Saver saver = app.getBean(PostgresSaver.class);
            assertThat(saver.recent(owner)).containsExactly(new ConversationSummary(sessionId, "销售周报", before));
            assertThat(saver.snapshot(owner, sessionId, true).orElseThrow().getRuns().get(0).getMessages())
                    .extracting(message -> message.getText()).containsExactly("第一问", "第一答");
            assertThat(saver.begin(owner, sessionId, new UserMessage("继续"), null, true).isCheckpointRestored()).isTrue();
            assertThat(saver.recent(owner)).extracting(ConversationSummary::getTitle).containsExactly("销售周报");
        }
    }
}
