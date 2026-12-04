package com.metricplatform.runtimeimpl.api;

import com.metricplatform.runtimeimpl.persistence.ConversationStore;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.TransactionException;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.HandlerMethodValidationException;
import org.springframework.web.server.ResponseStatusException;

/**
 * API 错误仅暴露可恢复信息，不返回供应商响应、凭据或内部堆栈。
 */
@RestControllerAdvice
public class ChatExceptionHandler {

    @ExceptionHandler({MethodArgumentNotValidException.class, HttpMessageNotReadableException.class,
            HandlerMethodValidationException.class})
    public ResponseEntity<ApiError> invalidRequest(Exception exception) {
        return ResponseEntity.badRequest().contentType(MediaType.APPLICATION_JSON).body(new ApiError("INVALID_REQUEST",
                "请求参数无效：请提供有效会话标识和 1–16000 字的非空消息。"));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<ApiError> unavailable(ResponseStatusException exception) {
        return ResponseEntity.status(exception.getStatusCode()).contentType(MediaType.APPLICATION_JSON)
                .body(new ApiError("MODEL_NOT_CONFIGURED",
                "尚未配置模型，请在服务端设置 AI_API_KEY 和 AI_MODEL 后重启。"));
    }

    @ExceptionHandler(ConversationStore.Conflict.class)
    public ResponseEntity<ApiError> activeConversation() {
        return ResponseEntity.status(HttpStatus.CONFLICT).contentType(MediaType.APPLICATION_JSON)
                .body(new ApiError("ACTIVE_RUN", "该会话正在运行，请等本轮结束。"));
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    public ResponseEntity<ApiError> historyUnavailable() {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).contentType(MediaType.APPLICATION_JSON)
                .body(new ApiError("HISTORY_UNAVAILABLE", "对话存储暂时不可用。"));
    }

    public record ApiError(String code, String message) {
    }
}
