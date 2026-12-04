package com.metricplatform.runtimeimpl.api;

import java.util.List;

import com.metricplatform.runtimeimpl.agent.AgentEvent;
import com.metricplatform.runtimeimpl.persistence.ConversationStore;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Pattern;

import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import reactor.core.publisher.Flux;

/**
 * SSE 对话 API，流式事件由本地 Agent 生成。
 */
@RestController
@RequestMapping("/api")
public class ChatController {

    private final ChatService service;

    public ChatController(ChatService service) {
        this.service = service;
    }

    @GetMapping("/config")
    public ChatService.Configuration configuration() {
        return this.service.configuration();
    }

    @PostMapping(value = "/chat/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<Flux<ServerSentEvent<AgentEvent>>> stream(@Valid @RequestBody ChatRequest request) {
        Flux<ServerSentEvent<AgentEvent>> events = this.service.stream(request)
                .map(event -> ServerSentEvent.builder(event).event(event.type().name()).build());
        return ResponseEntity.ok().contentType(MediaType.TEXT_EVENT_STREAM)
                .cacheControl(CacheControl.noStore()).header("X-Accel-Buffering", "no").body(events);
    }

    @GetMapping("/conversations")
    public ResponseEntity<List<ConversationStore.Summary>> recent() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(this.service.recent());
    }

    @GetMapping("/conversations/{threadId}")
    public ResponseEntity<ConversationView> history(
            @PathVariable @Pattern(regexp = "[a-zA-Z0-9_-]{1,100}") String threadId) {
        return this.service.history(threadId).map(body -> ResponseEntity.ok()
                .cacheControl(CacheControl.noStore()).body(body))
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @DeleteMapping("/conversations/{threadId}")
    public ResponseEntity<Void> clearMemory(
            @PathVariable @Pattern(regexp = "[a-zA-Z0-9_-]{1,100}") String threadId) {
        this.service.clearMemory(threadId);
        return ResponseEntity.noContent().build();
    }
}
