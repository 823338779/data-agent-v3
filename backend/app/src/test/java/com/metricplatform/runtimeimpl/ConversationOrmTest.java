package com.metricplatform.runtimeimpl;

import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.metricplatform.runtimeimpl.persistence.ConversationRunStatus;
import com.metricplatform.runtimeimpl.persistence.Saver;
import com.metricplatform.runtimeimpl.persistence.entity.ChatMessageEntity;
import com.metricplatform.runtimeimpl.persistence.entity.ChatRunEntity;
import com.metricplatform.runtimeimpl.persistence.entity.ChatSessionEntity;
import com.metricplatform.runtimeimpl.persistence.service.ChatMessageService;
import com.metricplatform.runtimeimpl.persistence.service.ChatRunService;
import com.metricplatform.runtimeimpl.persistence.service.ChatSessionService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证三个数据库实体的列映射和一次提问的跨表落库。 */
@SpringBootTest
class ConversationOrmTest extends PostgresSupport {
    /** 从应用使用的存储入口登记、结束运行。 */
    @Autowired private Saver saver;
    /** 查询同一事务创建的会话行。 */
    @Autowired private ChatSessionService sessions;
    /** 读取运行状态对应的数据库列。 */
    @Autowired private ChatRunService runs;
    /** 按运行内序号检查已保存的提问和回复。 */
    @Autowired private ChatMessageService messages;

    @Test
    void mapsEachTableAndReadsCommittedRecordsThroughItsService() {
        var run = saver.begin("orm-mapping", new UserMessage("验证 ORM 分层"));
        saver.finish(run.getRunId(), ConversationRunStatus.COMPLETED, null, 1, 1, new AssistantMessage("已保存"));

        assertThat(TableInfoHelper.getTableInfo(ChatSessionEntity.class).getTableName()).isEqualTo("chat_session");
        assertThat(TableInfoHelper.getTableInfo(ChatRunEntity.class).getTableName()).isEqualTo("chat_run");
        assertThat(TableInfoHelper.getTableInfo(ChatMessageEntity.class).getTableName()).isEqualTo("chat_message");
        assertThat(sessions.getById("orm-mapping").getTitle()).isEqualTo("验证 ORM 分层");
        assertThat(runs.getById(run.getRunId()).getRunStatus()).isEqualTo(ConversationRunStatus.COMPLETED.name());
        assertThat(messages.lambdaQuery().eq(ChatMessageEntity::getRunId, run.getRunId())
                .orderByAsc(ChatMessageEntity::getMessageSequence).list()).extracting(ChatMessageEntity::getContent)
                .containsExactly("验证 ORM 分层", "已保存");
    }
}
