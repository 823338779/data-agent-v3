package com.dataagent.app.api;

import com.dataagent.model.api.ApiError;

import com.dataagent.runtime.persistence.ActiveConversationRunException;
import com.dataagent.runtime.workflow.StaleWorkflowFeedbackException;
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
                "请求参数无效，请检查输入格式和必填项。"));
    }

    @ExceptionHandler(ResponseStatusException.class)
    public ResponseEntity<ApiError> unavailable(ResponseStatusException exception) {
        return ResponseEntity.status(exception.getStatusCode()).contentType(MediaType.APPLICATION_JSON)
                .body(new ApiError("REQUEST_FAILED", exception.getReason()));
    }

    @ExceptionHandler(ActiveConversationRunException.class)
    public ResponseEntity<ApiError> activeConversation(ActiveConversationRunException exception) {
        return ResponseEntity.status(HttpStatus.CONFLICT).contentType(MediaType.APPLICATION_JSON)
                .body(new ApiError("ACTIVE_RUN", exception.getMessage()));
    }

    @ExceptionHandler(StaleWorkflowFeedbackException.class)
    public ResponseEntity<ApiError> staleFeedback(StaleWorkflowFeedbackException exception) {
        return ResponseEntity.status(HttpStatus.CONFLICT).contentType(MediaType.APPLICATION_JSON)
                .body(new ApiError("STALE_FEEDBACK", exception.getMessage()));
    }

    @ExceptionHandler({DataAccessException.class, TransactionException.class})
    public ResponseEntity<ApiError> historyUnavailable() {
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).contentType(MediaType.APPLICATION_JSON)
                .body(new ApiError("HISTORY_UNAVAILABLE", "对话存储暂时不可用。"));
    }
}
