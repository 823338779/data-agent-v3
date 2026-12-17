package com.dataagent.app.api;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.api.ChatConfigResponse;
import com.dataagent.model.api.ConversationHistoryResponse;
import com.dataagent.model.api.ConversationTitleRequest;
import com.dataagent.model.api.ChatRequest;

import java.util.List;
import com.dataagent.model.account.AccountPrincipal;
import org.springframework.security.core.annotation.AuthenticationPrincipal;

import com.dataagent.model.agent.AgentEvent;
import com.dataagent.model.persistence.ConversationSummary;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;
import lombok.RequiredArgsConstructor;

import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Flux;

/**
 * SSE 对话 API，流式事件由本地 Agent 生成。
 */
@RestController
@RequestMapping("/api")
@RequiredArgsConstructor
public class ChatController {

    /** 处理配置查询、提问和会话历史的应用服务。 */
    private final ChatService chatService;

    @GetMapping("/config")
    public ChatConfigResponse configuration() {
        return this.chatService.configuration();
    }

    @PostMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<Flux<ServerSentEvent<AgentEvent>>> stream(@AuthenticationPrincipal AccountPrincipal account, @Valid @RequestBody ChatRequest request) {
        // HTTP 层从登录主体取身份，只负责把运行事件封装成 SSE。
        Flux<ServerSentEvent<AgentEvent>> events = this.chatService.stream(new AccountIdentity(account.userId()), request)
                .map(event -> ServerSentEvent.builder(event).event(event.getEventType().name()).build());
        return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM)
                .cacheControl(CacheControl.noStore()).header("X-Accel-Buffering", "no").body(events);
    }

    @GetMapping("/conversations")
    public ResponseEntity<List<ConversationSummary>> recent(@AuthenticationPrincipal AccountPrincipal account) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(this.chatService.recent(new AccountIdentity(account.userId())));
    }

    @GetMapping("/conversations/{sessionId}")
    public ResponseEntity<ConversationHistoryResponse> history(@AuthenticationPrincipal AccountPrincipal account,
            @PathVariable @Pattern(regexp = "[a-zA-Z0-9_-]{1,100}") String sessionId) {
        return this.chatService.history(new AccountIdentity(account.userId()), sessionId).map(body -> ResponseEntity.ok()
                .cacheControl(CacheControl.noStore()).body(body))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @PutMapping("/conversations/{sessionId}/title")
    public ResponseEntity<ConversationTitleRequest> rename(@AuthenticationPrincipal AccountPrincipal account,
            @PathVariable @Pattern(regexp = "[a-zA-Z0-9_-]{1,100}") String sessionId,
            @Valid @RequestBody ConversationTitleRequest request) {
        this.chatService.rename(new AccountIdentity(account.userId()), sessionId, request.title());
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(request);
    }

    @DeleteMapping("/conversations/{sessionId}")
    public ResponseEntity<Void> clearMemory(@AuthenticationPrincipal AccountPrincipal account,
            @PathVariable @Pattern(regexp = "[a-zA-Z0-9_-]{1,100}") String sessionId) {
        this.chatService.clearMemory(new AccountIdentity(account.userId()), sessionId);
        return ResponseEntity.noContent().build();
    }
}
