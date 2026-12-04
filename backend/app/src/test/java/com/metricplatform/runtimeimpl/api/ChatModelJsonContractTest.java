package com.metricplatform.runtimeimpl.api;

import java.util.List;
import java.util.Map;

import com.metricplatform.runtimeimpl.agent.AgentEvent;
import com.metricplatform.runtimeimpl.agent.AgentEventTypeEnum;
import com.metricplatform.runtimeimpl.agent.AgentToolCall;
import com.metricplatform.runtimeimpl.agent.ConversationTranscript;
import com.metricplatform.runtimeimpl.persistence.ConversationRun;
import com.metricplatform.runtimeimpl.persistence.ConversationRunStatus;
import com.metricplatform.runtimeimpl.persistence.ConversationSnapshot;
import com.metricplatform.runtimeimpl.persistence.ConversationSummary;
import com.metricplatform.runtimeimpl.persistence.entity.ChatMessageEntity;
import com.metricplatform.runtimeimpl.persistence.service.ChatMessageService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.part.TextPart;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import tools.jackson.databind.json.JsonMapper;

import static org.assertj.core.api.Assertions.assertThat;

/** 使用已发布的 JSON 字段验证模型改名后的历史存储和客户端契约。 */
class ChatModelJsonContractTest {
    /** 与对话记录编解码器相同的 Jackson 默认配置。 */
    private final JsonMapper json = JsonMapper.builder().build();

    @Test
    void readsPreviouslyStoredToolRequestsAsSpringAiCalls() {
        var row = new ChatMessageEntity();
        row.setRole("assistant");
        row.setContent("");
        row.setToolCallsJson("""
                [{"id":"call-1","name":"calculate","arguments":"{}"}]
                """);
        assertThat(ChatMessageService.toMessage(row)).isInstanceOfSatisfying(AssistantMessage.class,
                assistant -> assertThat(assistant.getToolCalls())
                        .containsExactly(new AssistantMessage.ToolCall("call-1", "function", "calculate", "{}")));
    }

    @Test
    void preservesPublicEventAndHistoryPropertyNames() {
        AgentToolCall tool = new AgentToolCall("call-1", "calculate", "{}", "3", false, 12L);
        var event = new AgentEvent(AgentEventTypeEnum.TOOL_COMPLETED, "session-1", 2, null, tool, null);
        String toolJson = """
                {"id":"call-1","name":"calculate","arguments":"{}","result":"3","error":false,"durationMs":12}
                """;
        assertThat(json.readTree(json.writeValueAsString(event))).isEqualTo(json.readTree("""
                {"type":"TOOL_COMPLETED","sessionId":"session-1","iteration":2,"text":null,"tool":%s,"status":null}
                """.formatted(toolJson)));

        var assistant = ConversationTranscript.restoreAssistant(1, 2, "",
                List.of(new AssistantMessage.ToolCall("call-1", "function", "calculate", "{}")), false);
        var receipt = ConversationTranscript.restoreToolReceipt(2, 2, 1,
                new ToolResultPart("call-1", "calculate", List.of(TextPart.of("3")), false, null, Map.of()), 12L);
        var run = new ConversationRun("run-1", ConversationRunStatus.COMPLETED, null, List.of(assistant, receipt));
        var history = ConversationViewMapper.from(new ConversationSnapshot(
                new ConversationSummary("session-1", "历史会话", null), List.of(run)));
        assertThat(json.readTree(json.writeValueAsString(history))).isEqualTo(json.readTree("""
                {"id":"session-1","title":"历史会话","messages":[
                    {"id":"run-1:assistant","role":"assistant","content":null,"parts":[
                        {"kind":"tool","iteration":2,"text":null,"tool":%s,"state":"success"}
                    ],"state":"completed","phase":"model","note":null}
                ]}
                """.formatted(toolJson)));
    }
}
