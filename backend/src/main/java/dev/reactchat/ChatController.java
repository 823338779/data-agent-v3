package dev.reactchat;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.UUID;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

@RestController
@RequestMapping(ChatController.SESSIONS)
class ChatController {
    static final String SESSIONS = "/api/sessions";
    private static final String TURNS = "/{id}/turns";
    private static final String STREAM = TURNS + "/stream";
    private static final String DISABLE_BUFFERING = "X-Accel-Buffering";
    private static final String NO_BUFFERING = "no";
    private static final String NO_CACHE_STORAGE = "no-store";
    /** SSE 以空行分隔事件，data 使用 JSON 编码以保留正文与工具结果的换行。 */
    private static final String SSE_FRAME = "event: %s\ndata: %s\n\n";
    private static final int MAX_QUESTION_LENGTH = 16000;
    /** 负责会话读取与单轮提交。 */
    private final ChatService service;
    /** 按行编码流式事件，避免工具结果里的换行拆散一条事件。 */
    private final ObjectMapper mapper;

    ChatController(ChatService service, ObjectMapper mapper) {
        this.service = service;
        this.mapper = mapper;
    }

    /** requestId 标识一次发送，question 为用户输入。 */
    record SendRequest(UUID requestId, String question) { }

    @GetMapping
    List<ChatService.Session> sessions() {
        return service.sessions();
    }

    @PostMapping
    @ResponseStatus(HttpStatus.CREATED)
    ChatService.Session create() {
        return service.create();
    }

    @GetMapping(TURNS)
    List<ChatService.Turn> history(@PathVariable UUID id) {
        return service.turns(id);
    }

    @PostMapping(TURNS)
    ChatService.Turn send(@PathVariable UUID id, @RequestBody SendRequest request) throws Exception {
        return execute(id, request, new TurnEvents(null));
    }

    @PostMapping(value = STREAM, produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    void stream(@PathVariable UUID id, @RequestBody SendRequest request, HttpServletResponse response) throws Exception {
        response.setContentType(MediaType.TEXT_EVENT_STREAM_VALUE);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setHeader(HttpHeaders.CACHE_CONTROL, NO_CACHE_STORAGE);
        response.setHeader(DISABLE_BUFFERING, NO_BUFFERING);
        TurnEvents events = new TurnEvents(event -> {
            try {
                String frame = SSE_FRAME.formatted(event.type(), mapper.writeValueAsString(event.data()));
                response.getOutputStream().write(frame.getBytes(StandardCharsets.UTF_8));
                response.flushBuffer();
            } catch (IOException ex) {
                throw new UncheckedIOException(ex);
            }
        });
        // 事务提交后才发送 done；已开始的响应通过流内终止事件报告错误。
        try {
            ChatService.Turn turn = execute(id, request, events);
            events.emit(TurnEvents.DONE, turn);
        } catch (UncheckedIOException disconnected) {
            throw disconnected.getCause();
        } catch (Exception failure) {
            // 首个事件之前还能设置 HTTP 状态，响应体继续使用 SSE 帧。
            if (!response.isCommitted()) {
                response.setStatus(failure instanceof ResponseStatusException status
                        ? status.getStatusCode().value() : HttpStatus.INTERNAL_SERVER_ERROR.value());
            }
            String message = failure instanceof ResponseStatusException status ? status.getReason() : "本轮回复中断，请重试";
            events.emit(TurnEvents.ERROR, message);
        }
    }

    private ChatService.Turn execute(UUID id, SendRequest request, TurnEvents events) throws Exception {
        // 在获取会话锁和调用模型之前拒绝缺失标识、空白消息与超长输入。
        if (request.requestId() == null || request.question() == null || request.question().isBlank()
                || request.question().length() > MAX_QUESTION_LENGTH) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请提供请求标识及 1 至 16000 字的消息");
        }
        try {
            return service.send(id, request.requestId(), request.question().strip(), events);
        } catch (CannotAcquireLockException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "此会话正在回复，请稍后重试");
        }
    }
}
