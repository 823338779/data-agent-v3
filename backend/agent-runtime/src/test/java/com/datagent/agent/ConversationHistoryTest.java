package com.datagent.agent;

import com.datagent.persistence.SessionMessage;
import com.datagent.tool.CurrentTimeTool;
import com.datagent.tool.MemoryTool;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.ObjectMapper;
import static org.assertj.core.api.Assertions.assertThat;

class ConversationHistoryTest {
    private final ConversationContextService contexts = new ConversationContextService(new ObjectMapper(), 32768, 2048, 768);

    @ParameterizedTest
    @CsvSource({"search_assets,'\"assetTypes\":[\"METRIC\"]'", "search_metrics,'\"keyword\":\"sales\"'"})
    void historicalSearchKeepsAssetsButCannotSupplyTheNextTurnsCursor(String toolName, String filter) {
        // 重放先查指标再查维度时进入下一轮的模型历史，保留原始调用供会话页面展示。
        var call = new SessionMessage.ToolCall("page", toolName, "{" + filter + ",\"cursor\":\"old-token\"}");
        var receipt = SessionMessage.result(call, "{\"items\":[{\"name\":\"sales\"}],\"nextCursor\":\"another-token\"}", true);
        var source = List.of(SessionMessage.assistant("", List.of(call)), receipt);
        var history = contexts.historyMessages(source);
        assertThat(history.getFirst().calls().getFirst().arguments()).isEqualTo("{" + filter + "}");
        assertThat(history.toString()).contains("sales", "hasMore").doesNotContain("old-token", "another-token");
        assertThat(source.toString()).contains("old-token", "another-token");
    }

    @Test void retainsHistoricalMemoryCallsAndReceiptsInOriginalOrder() {
        var user = SessionMessage.user("更新偏好");
        var read = new SessionMessage.ToolCall("x", MemoryTool.NAME, "{\"action\":\"read\"}");
        var edit = new SessionMessage.ToolCall("m", MemoryTool.NAME, "{\"action\":\"edit\",\"old_string\":\"私有旧行\"}");
        var legacy = new SessionMessage.ToolCall("l", "edit_memory", "{\"old_string\":\"私有旧行\"}");
        var legacyResult = SessionMessage.result(legacy, "旧工具回执", true);
        var time = new SessionMessage.ToolCall("t", CurrentTimeTool.NAME, "{}");
        // 同一批混合工具使用各自回执；下一批非记忆工具还可复用之前的 ID。
        var reused = new SessionMessage.ToolCall("m", CurrentTimeTool.NAME, "{}");
        var timeResult = SessionMessage.result(time, "时间", true);
        var later = SessionMessage.assistant("", List.of(reused));
        var laterResult = SessionMessage.result(reused, "另一次查询", true);
        var source = List.of(user, SessionMessage.assistant("", List.of(read)), SessionMessage.result(read, "私有原文", true),
                SessionMessage.assistant("查询中", List.of(time, edit, legacy)), SessionMessage.result(edit, "写入失败", false),
                timeResult, legacyResult, later, laterResult, SessionMessage.assistant("完成", List.of(read)), SessionMessage.result(read, "私有原文", true));

        assertThat(contexts.historyMessages(source)).containsExactlyElementsOf(source);
        assertThat(source.get(1).calls()).containsExactly(read);
    }

    @Test void retainsOnlyReceiptsThatMatchAnUnconsumedCallInTheCurrentBatch() {
        var time = new SessionMessage.ToolCall("t", CurrentTimeTool.NAME, "{}");
        var assistant = SessionMessage.assistant("", List.of(time));
        var receipt = SessionMessage.result(time, "时间", true);
        var other = SessionMessage.result(new SessionMessage.ToolCall("x", CurrentTimeTool.NAME, "{}"), "无对应调用", true);
        // 忽略调用之前、没有匹配 ID 或已消费 ID 的回执，保留本批成功配对的调用。
        var messages = List.of(receipt, assistant, other, receipt, receipt);
        assertThat(contexts.historyMessages(messages)).containsExactly(assistant, receipt);
    }
}
