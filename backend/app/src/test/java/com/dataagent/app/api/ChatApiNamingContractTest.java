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
import com.dataagent.model.chat.PendingQuestion;
import com.dataagent.model.chat.QuestionReply;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

class ChatApiNamingContractTest {
    private final JsonMapper jsonMapper = JsonMapper.builder().build();

    @Test void memoryReplyIsBoundToOneProposal() {
        List<String> actions = List.of("confirmMemoryUpdate", "cancelMemory");
        PendingQuestion first = new PendingQuestion("call-1", "修改？", List.of(), "memory", actions, false, "p1");
        PendingQuestion second = new PendingQuestion("call-1", "修改？", List.of(), "memory", actions, false, "p2");
        QuestionReply reply = jsonMapper.readValue("""
                {"toolCallId":"call-1","action":"confirmMemoryUpdate","confirmationId":"p1"}
                """, QuestionReply.class);
        assertTrue(first.accepts(reply, "确认修改"));
        assertFalse(second.accepts(reply, "确认修改"));
        assertFalse(first.accepts(new QuestionReply("call-1", null), "确认"));
        assertFalse(first.accepts(new QuestionReply("call-1", "confirmMemoryUpdate"), "确认修改"));
        assertFalse(first.accepts(new QuestionReply("call-1", "confirmMemoryDelete", "p1"), "确认删除"));
        PendingQuestion ask = new PendingQuestion("call-1", "继续？", List.of());
        assertFalse(ask.accepts(new QuestionReply("call-1", null, "p1"), "确认"));
        assertEquals(Set.of("toolCallId", "question", "options", "kind", "actions", "allowFreeText", "confirmationId"),
                jsonMapper.convertValue(first, Map.class).keySet());
    }

    @Test void toolAndEventKeepLegacyKeys() {
        AgentToolCall tool = new AgentToolCall("c1", "git_read", "{}", "失败", true, 5L);
        Map<?, ?> toolJson = jsonMapper.convertValue(tool, Map.class);
        assertEquals(Set.of("id", "name", "arguments", "result", "error", "durationMs"), toolJson.keySet());
        assertEquals("失败", toolJson.get("result"));
        assertEquals(Boolean.TRUE, toolJson.get("error"));
        AgentEvent event = new AgentEvent(AgentEventType.TOOL_COMPLETED, "s1", 1, null, tool, null, null);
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
