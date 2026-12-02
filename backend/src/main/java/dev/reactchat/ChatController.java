package dev.reactchat;

import org.springframework.dao.CannotAcquireLockException;
import org.springframework.http.HttpStatus;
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

@RestController
@RequestMapping(ChatController.SESSIONS)
class ChatController {
    static final String SESSIONS = "/api/sessions";
    private static final String TURNS = "/{id}/turns";
    private static final int MAX_QUESTION_LENGTH = 16000;
    /** 负责会话读取与单轮提交。 */
    private final ChatService service;

    ChatController(ChatService service) {
        this.service = service;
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
        // 在获取会话锁和调用模型之前拒绝缺失标识、空白消息与超长输入。
        if (request.requestId() == null || request.question() == null || request.question().isBlank()
                || request.question().length() > MAX_QUESTION_LENGTH) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "请提供请求标识及 1 至 16000 字的消息");
        }
        try {
            return service.send(id, request.requestId(), request.question().strip());
        } catch (CannotAcquireLockException ex) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "此会话正在回复，请稍后重试");
        }
    }
}
