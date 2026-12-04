package com.metricplatform.runtimeimpl;

import java.util.List;
import java.util.Map;

import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.metricplatform.runtimeimpl.persistence.ConversationRunStatus;
import com.metricplatform.runtimeimpl.persistence.Saver;
import com.metricplatform.runtimeimpl.persistence.entity.ChatRunEntity;
import com.metricplatform.runtimeimpl.persistence.entity.ChatSessionEntity;
import com.metricplatform.runtimeimpl.persistence.service.ChatRunService;
import com.metricplatform.runtimeimpl.persistence.service.ChatSessionService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.session.SessionService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.DataAccessException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 验证会话和运行的 ORM 映射，以及同一事务写入的 Spring AI 消息。 */
@SpringBootTest
class ConversationOrmTest extends PostgresSupport {
    /** 从应用使用的存储入口登记、结束运行。 */
    @Autowired private Saver saver;
    /** 查询同一事务创建的会话行。 */
    @Autowired private ChatSessionService sessions;
    /** 读取运行状态对应的数据库列。 */
    @Autowired private ChatRunService runs;
    /** 按运行内序号检查已保存的提问和回复。 */
    @Autowired private SessionService messages;

    @Test
    void mapsEachTableAndReadsCommittedRecordsThroughItsService() {
        var run = saver.begin("orm-mapping", new UserMessage("验证 ORM 分层"));
        saver.finish(run.getRunId(), ConversationRunStatus.COMPLETED, null, 1, 1, new AssistantMessage("已保存"));

        assertThat(TableInfoHelper.getTableInfo(ChatSessionEntity.class).getTableName()).isEqualTo("chat_session");
        assertThat(TableInfoHelper.getTableInfo(ChatRunEntity.class).getTableName()).isEqualTo("chat_run");
        assertThat(sessions.getById("orm-mapping").getTitle()).isEqualTo("验证 ORM 分层");
        assertThat(runs.getById(run.getRunId()).getRunStatus()).isEqualTo(ConversationRunStatus.COMPLETED.name());
        assertThat(messages.findById("orm-mapping").expiresAt()).isNull();
        assertThat(messages.getEventVersion("orm-mapping")).isEqualTo(2);
        assertThat(messages.getMessages("orm-mapping")).extracting(Message::getText)
                .containsExactly("验证 ORM 分层", "已保存");
    }

    @Test
    void rejectsDuplicateAndOrphanReceiptsWithoutChangingCommittedHistory() {
        String sessionId = "receipt-constraints";
        String runId = saver.begin(sessionId, new UserMessage("检查工具回执")).getRunId();
        var call = new AssistantMessage.ToolCall("call", "function", "calculate", "{}");
        var receipt = new ToolResultPart(call.id(), call.name(), List.of(TextPart.of("42")), false, null, Map.of());
        saver.appendAssistant(runId, 1, 1, AssistantMessage.builder().content("").toolCalls(List.of(call)).build());
        saver.appendToolResult(runId, 2, 1, 1, receipt, 7);

        assertThatThrownBy(() -> saver.appendToolResult(runId, 3, 1, 1, receipt, 7))
                .isInstanceOf(DataAccessException.class);
        assertThatThrownBy(() -> saver.appendToolResult(runId, 3, 1, 99, receipt, 7))
                .isInstanceOf(DataAccessException.class);
        assertThat(messages.getEventVersion(sessionId)).isEqualTo(3);
        saver.finish(runId, ConversationRunStatus.COMPLETED, null, 3, 2, new AssistantMessage("已完成"));
        assertThat(messages.getMessages(sessionId)).hasSize(4);
    }
}
