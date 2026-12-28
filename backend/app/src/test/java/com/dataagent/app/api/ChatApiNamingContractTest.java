package com.dataagent.app.api;

import com.dataagent.model.account.PlatformTokenUpdateRequest;
import com.dataagent.model.account.RepositoryConfigurationRequest;
import com.dataagent.model.account.RepositoryConfigurationResponse;
import com.dataagent.model.account.AccountProfileResponse;
import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.agent.AgentEventType;
import com.dataagent.model.agent.AgentToolCall;
import com.dataagent.model.api.ChatConfigResponse;
import com.dataagent.model.api.ChatRequest;
import com.dataagent.model.api.ConversationHistoryResponse;
import com.dataagent.model.api.ConversationMessagePartView;
import com.dataagent.model.api.ConversationMessageView;
import com.dataagent.model.chat.PendingQuestion;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

class ChatApiNamingContractTest {
    @Test void legacyChatWithoutOds() {
        ConversationHistoryResponse history = new ConversationHistoryResponse("s", "t", List.of(), null);
        assertEquals(Set.of("id", "title", "messages"), jsonMapper.convertValue(history, Map.class).keySet());
        ChatRequest request = jsonMapper.readValue("{\"sessionId\":\"s\",\"message\":\"你好\"}", ChatRequest.class);
        assertNull(request.getOdsSelection());
        UUID id = UUID.randomUUID();
        request = jsonMapper.readValue("""
                {"sessionId":"s","message":"你好","odsSelection":{"dataSourceId":"%s","scopeVersion":1}}
                """.formatted(id), ChatRequest.class);
        assertEquals(id, request.getOdsSelection().dataSourceId());
    }

    @Test void odsCredentialsAreWriteOnly() {
        JsonMapper mapper = JsonMapper.builder().build();
        com.dataagent.model.ods.OdsSourceInput input = mapper.readValue(
                "{\"host\":\"warehouse\",\"port\":9030,\"password\":\"private-token\"}",
                com.dataagent.model.ods.OdsSourceInput.class);
        assertEquals("private-token", input.password());
        assertFalse(input.toString().contains("private-token"));
        assertFalse(mapper.writeValueAsString(input).contains("private-token"));
    }


    @Test void planFeedbackReadsWaitingRunId() {
        com.dataagent.model.api.ChatRequest request = jsonMapper.readValue("""
                {"sessionId":"s","message":"好","feedback":{"toolCallId":"q","waitingRunId":"r1"}}
                """, com.dataagent.model.api.ChatRequest.class);
        assertEquals("r1", request.getQuestionReply().waitingRunId());
    }


    @Test void conversationHistoryResponseKeepsWireContract() {
        ConversationMessageView user = ConversationMessageView.user("r1:user", "查口径");
        ConversationMessageView assistant = ConversationMessageView.assistant("r1:assistant",
                List.of(ConversationMessagePartView.reasoning(1, "先思考"), ConversationMessagePartView.text(1, "结论")),
                "completed", "model", null, null);
        ConversationHistoryResponse response = new ConversationHistoryResponse("s1", "标题", List.of(user, assistant), null);
        Map<?, ?> json = jsonMapper.convertValue(response, Map.class);
        assertEquals(Set.of("id", "title", "messages"), json.keySet());
        List<?> messages = (List<?>) json.get("messages");
        Map<?, ?> assistantJson = (Map<?, ?>) messages.get(1);
        assertEquals(Set.of("id", "role", "content", "parts", "state", "phase", "note"), assistantJson.keySet());
        List<?> parts = (List<?>) assistantJson.get("parts");
        Map<?, ?> reasoningJson = (Map<?, ?>) parts.get(0);
        assertEquals(Set.of("kind", "iteration", "text", "tool", "state"), reasoningJson.keySet());
        assertEquals("reasoning", reasoningJson.get("kind"));
    }

    @Test void reasoningDeltaKeepsWireContract() {
        AgentEvent event = AgentEvent.reasoningDelta("s1", 2, "先核对口径");
        Map<?, ?> json = jsonMapper.convertValue(event, Map.class);
        assertEquals(Set.of("type", "sessionId", "iteration", "text", "tool", "status"), json.keySet());
        assertEquals("REASONING_DELTA", json.get("type"));
        assertEquals("s1", json.get("sessionId"));
        assertEquals(2, json.get("iteration"));
        assertEquals("先核对口径", json.get("text"));
        assertNull(json.get("tool"));
        assertNull(json.get("status"));
    }

    @Test void keepsWireContract() {
        AgentEvent event = AgentEvent.planUpdated("s", 2, new com.dataagent.model.plan.ExecutionPlan(
                "p", "r", 1, "目标", com.dataagent.model.plan.PlanStatus.RUNNING, null, List.of()));
        Map<?, ?> json = jsonMapper.convertValue(event, Map.class);
        assertEquals("PLAN_UPDATED", json.get("type"));
        assertTrue(json.containsKey("status"));
        assertNull(json.get("status"));
        assertEquals("p", ((Map<?, ?>) json.get("plan")).get("planId"));
    }

    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    @Test void toolAndEventKeepLegacyKeys() {
        AgentToolCall tool = new AgentToolCall("c1", "git_read", "{}", "失败", true, 5L);
        Map<?, ?> toolJson = jsonMapper.convertValue(tool, Map.class);
        assertEquals(Set.of("id", "name", "arguments", "result", "error", "durationMs"), toolJson.keySet());
        assertEquals("失败", toolJson.get("result"));
        assertEquals(Boolean.TRUE, toolJson.get("error"));
        AgentEvent event = new AgentEvent(AgentEventType.TOOL_COMPLETED, "s1", 1, null, tool, null, null, null);
        Map<?, ?> eventJson = jsonMapper.convertValue(event, Map.class);
        assertEquals(Set.of("type", "sessionId", "iteration", "text", "tool", "status"), eventJson.keySet());
        assertEquals("TOOL_COMPLETED", eventJson.get("type"));
        event.setPendingQuestion(new PendingQuestion("c2", "继续？", List.of("是")));
        Map<?, ?> questionJson = (Map<?, ?>) jsonMapper.convertValue(event, Map.class).get("pendingQuestion");
        assertEquals(Set.of("toolCallId", "question", "options", "kind", "actions", "allowFreeText"), questionJson.keySet());
        assertEquals(Boolean.TRUE, questionJson.get("allowFreeText"));
    }

    @Test void configurationKeepsLegacyKeys() {
        ChatConfigResponse response = new ChatConfigResponse(true, "model", List.of());
        Map<?, ?> json = jsonMapper.convertValue(response, Map.class);
        assertEquals(Set.of("configured", "model", "missing"), json.keySet());
        assertEquals(Boolean.TRUE, json.get("configured"));
        assertEquals("model", json.get("model"));
    }

    @Test void chatRequestReadsLegacyFeedback() {
        ChatRequest request = jsonMapper.readValue("""
                {"sessionId":"s1","message":"修改","feedback":{"toolCallId":"call-2","action":"revise"}}
                """, ChatRequest.class);
        assertEquals("call-2", request.getQuestionReply().toolCallId());
        assertEquals("revise", request.getQuestionReply().selectedAction());
        Map<?, ?> serialized = jsonMapper.convertValue(request, Map.class);
        assertTrue(serialized.containsKey("feedback"));
        assertFalse(serialized.containsKey("questionReply"));
    }

    @Test void accountRequestsAndResponsesKeepLegacyKeys() throws Exception {
        String input = """
                {"repository":"https://git.example/owner/repo","token":"test-token","expectedVersion":3}
                """;
        RepositoryConfigurationRequest request = jsonMapper.readValue(input, RepositoryConfigurationRequest.class);
        assertEquals("https://git.example/owner/repo", request.repositoryInput());
        assertEquals("test-token", request.giteaToken());
        assertEquals(3L, request.expectedConfigVersion());
        assertEquals(Set.of("repository", "token", "expectedVersion"), jsonMapper.convertValue(request, Map.class).keySet());
        PlatformTokenUpdateRequest platform = jsonMapper.readValue(
                "{\"token\":\"platform-test\",\"expectedVersion\":3}", PlatformTokenUpdateRequest.class);
        assertEquals("platform-test", platform.platformToken());
        assertFalse(platform.toString().contains("platform-test"));
        assertFalse(request.toString().contains("test-token"));

        RepositoryConfigurationResponse response = new RepositoryConfigurationResponse("owner/repo", true, false, 3, null);
        Set<String> keys = Set.of("repository", "tokenConfigured", "platformTokenConfigured", "configVersion", "updatedAt");
        assertEquals(keys, jsonMapper.convertValue(response, Map.class).keySet());
        com.fasterxml.jackson.databind.ObjectMapper securityJsonMapper = new com.fasterxml.jackson.databind.ObjectMapper();
        assertEquals(keys, securityJsonMapper.convertValue(response, Map.class).keySet());
        AccountProfileResponse profile = new AccountProfileResponse(UUID.randomUUID(), "user");
        assertEquals(Set.of("userId", "username"), securityJsonMapper.convertValue(profile, Map.class).keySet());
    }
}
