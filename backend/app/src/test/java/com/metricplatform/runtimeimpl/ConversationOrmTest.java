package com.metricplatform.runtimeimpl;

import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.metricplatform.runtimeimpl.persistence.ConversationStore;
import com.metricplatform.runtimeimpl.persistence.ConversationStore.Entry;
import com.metricplatform.runtimeimpl.persistence.ConversationStore.Status;
import com.metricplatform.runtimeimpl.persistence.entity.ChatMessageEntity;
import com.metricplatform.runtimeimpl.persistence.entity.ChatRunEntity;
import com.metricplatform.runtimeimpl.persistence.entity.ChatSessionEntity;
import com.metricplatform.runtimeimpl.persistence.service.ChatMessageService;
import com.metricplatform.runtimeimpl.persistence.service.ChatRunService;
import com.metricplatform.runtimeimpl.persistence.service.ChatSessionService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class ConversationOrmTest extends PostgresSupport {
    @Autowired private ConversationStore store;
    @Autowired private ChatSessionService sessions;
    @Autowired private ChatRunService runs;
    @Autowired private ChatMessageService messages;

    @Test
    void mapsEachTableAndReadsCommittedRecordsThroughItsService() {
        var run = store.begin("orm-mapping", "验证 ORM 分层");
        store.finish(run.id(), Status.COMPLETED, null, Entry.assistant(1, 1, "已保存", null, false));

        assertThat(TableInfoHelper.getTableInfo(ChatSessionEntity.class).getTableName()).isEqualTo("chat_session");
        assertThat(TableInfoHelper.getTableInfo(ChatRunEntity.class).getTableName()).isEqualTo("chat_run");
        assertThat(TableInfoHelper.getTableInfo(ChatMessageEntity.class).getTableName()).isEqualTo("chat_message");
        assertThat(sessions.getById("orm-mapping").getTitle()).isEqualTo("验证 ORM 分层");
        assertThat(runs.getById(run.id()).getStatus()).isEqualTo(Status.COMPLETED.name());
        assertThat(messages.lambdaQuery().eq(ChatMessageEntity::getRunId, run.id())
                .orderByAsc(ChatMessageEntity::getMessageSeq).list()).extracting(ChatMessageEntity::getContent)
                .containsExactly("验证 ORM 分层", "已保存");
    }
}
