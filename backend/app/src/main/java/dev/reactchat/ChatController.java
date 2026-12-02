package dev.reactchat;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.task.AsyncTaskExecutor;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.context.request.async.DeferredResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

@RestController
@RequestMapping(ChatController.SESSIONS)
class ChatController {
    static final String SESSIONS = "/api/sessions";
    private static final String TURNS = "/{id}/turns";
    private static final String STREAM = TURNS + "/stream";
    private static final String DISABLE_BUFFERING = "X-Accel-Buffering";
    private static final String NO_BUFFERING = "no";
    private static final String NO_CACHE_STORAGE = "no-store";
    private static final String APPLICATION_EXECUTOR = "applicationTaskExecutor";
    /** 沿用此前的请求行为，由上游模型调用决定时限。 */
    private static final long NO_SERVLET_TIMEOUT = 0L;
    /** 事件流对外声明 UTF-8 编码。 */
    private static final MediaType SSE_UTF8 = new MediaType(MediaType.TEXT_EVENT_STREAM, StandardCharsets.UTF_8);
    /** 已编码的 JSON 作为 UTF-8 文本写入 data 字段。 */
    private static final MediaType UTF8_TEXT = new MediaType(MediaType.TEXT_PLAIN, StandardCharsets.UTF_8);
    private static final int MAX_QUESTION_LENGTH = 16000;
    /** 负责会话读取与单轮提交。 */
    private final ChatService service;
    /** 将事件载荷编码为 JSON，保持前端的 SSE 解析格式。 */
    private final ObjectMapper mapper;
    /** 在请求线程返回后执行 Agent 和该轮数据库事务。 */
    private final AsyncTaskExecutor executor;

    ChatController(ChatService service, ObjectMapper mapper,
                   @Qualifier(APPLICATION_EXECUTOR) AsyncTaskExecutor executor) {
        this.service = service;
        this.mapper = mapper;
        this.executor = executor;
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
    DeferredResult<ResponseEntity<SseEmitter>> stream(@PathVariable UUID id, @RequestBody SendRequest request) {
        // 首个事件决定 HTTP 状态，SseEmitter 负责后续的消息分帧和刷新。
        DeferredResult<ResponseEntity<SseEmitter>> response = new DeferredResult<>(NO_SERVLET_TIMEOUT);
        SseEmitter emitter = new SseEmitter(NO_SERVLET_TIMEOUT);
        // 连接关闭只停止事件投递，Agent 与数据库事务由后台线程继续执行。
        AtomicBoolean streamClosed = new AtomicBoolean();
        response.onCompletion(() -> streamClosed.set(true));
        emitter.onCompletion(() -> streamClosed.set(true));
        executor.execute(() -> runStream(id, request, response, emitter, streamClosed));
        return response;
    }

    private void runStream(UUID id, SendRequest request, DeferredResult<ResponseEntity<SseEmitter>> response,
                           SseEmitter emitter, AtomicBoolean streamClosed) {
        TurnEvents events = new TurnEvents(event -> sendEvent(response, emitter, HttpStatus.OK, event, streamClosed));
        // 事务提交后才发送 done；已开始的响应通过流内终止事件报告错误。
        try {
            ChatService.Turn turn = execute(id, request, events);
            events.emit(TurnEvents.DONE, turn);
            if (!streamClosed.get()) {
                emitter.complete();
            }
        } catch (Exception failure) {
            // 写入异常由 Servlet 容器结束请求，连接已断开时无需再推送错误事件。
            if (streamClosed.get() || Thread.currentThread().isInterrupted()) {
                return;
            }
            // 仅首个事件能决定 HTTP 状态，后续错误用 SSE 事件报告。
            HttpStatusCode statusCode = failure instanceof ResponseStatusException status
                    ? status.getStatusCode() : HttpStatus.INTERNAL_SERVER_ERROR;
            String message = failure instanceof ResponseStatusException status ? status.getReason() : "本轮回复中断，请重试";
            try {
                sendEvent(response, emitter, statusCode, new TurnEvents.Event(TurnEvents.ERROR, message), streamClosed);
                if (!streamClosed.get()) {
                    emitter.complete();
                }
            } catch (RuntimeException sendFailure) {
                // 网络 I/O 异常由 Servlet 容器清理，其他发送错误由 MVC 完成异步请求。
                if (!streamClosed.get() && !response.setErrorResult(sendFailure)) {
                    emitter.completeWithError(sendFailure);
                }
            }
        }
    }

    private void sendEvent(DeferredResult<ResponseEntity<SseEmitter>> response, SseEmitter emitter,
                           HttpStatusCode status, TurnEvents.Event event, AtomicBoolean streamClosed) {
        if (streamClosed.get()) {
            return;
        }
        String json;
        try {
            json = mapper.writeValueAsString(event.data());
        } catch (JsonProcessingException ex) {
            throw new IllegalStateException("无法编码对话事件", ex);
        }
        // 先缓存首帧，再交给 MVC 写入响应；连接失效不向 Agent 的订阅链传播异常。
        try {
            emitter.send(SseEmitter.event().name(event.type()).data(json, UTF8_TEXT));
            if (!response.hasResult()) {
                ResponseEntity<SseEmitter> headers = ResponseEntity.status(status).contentType(SSE_UTF8)
                        .header(HttpHeaders.CACHE_CONTROL, NO_CACHE_STORAGE)
                        .header(DISABLE_BUFFERING, NO_BUFFERING)
                        .body(emitter);
                if (!response.setResult(headers)) {
                    streamClosed.set(true);
                }
            }
        } catch (IOException | IllegalStateException disconnected) {
            streamClosed.set(true);
        }
    }

    private ChatService.Turn execute(UUID id, SendRequest request, TurnEvents events) throws Exception {
        // 在获取会话锁和调用模型之前拒绝缺失标识、空白消息与超长输入。
        if (request.requestId() == null || request.question() == null || request.question().isBlank()
                || request.question().length() > MAX_QUESTION_LENGTH) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请提供请求标识及 1 至 16000 字的消息");
        }
        return service.send(id, request.requestId(), request.question().strip(), events);
    }
}
