package com.dataagent.app.knowledge;

import java.util.Map;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/** 统一转换知识库业务异常为标准 JSON 响应。 */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class KnowledgeExceptionHandler {

    @ExceptionHandler(KnowledgeNotFoundException.class)
    public ResponseEntity<Map<String, String>> handleNotFound(KnowledgeNotFoundException failure) {
        return jsonError(HttpStatus.NOT_FOUND, "KNOWLEDGE_NOT_FOUND", failure.getMessage());
    }

    @ExceptionHandler(KnowledgeConflictException.class)
    public ResponseEntity<Map<String, String>> handleConflict(KnowledgeConflictException failure) {
        return jsonError(HttpStatus.CONFLICT, "KNOWLEDGE_CONFLICT", failure.getMessage());
    }

    @ExceptionHandler(FeishuReadException.class)
    public ResponseEntity<Map<String, String>> handleFeishu(FeishuReadException failure) {
        HttpStatus status = switch (failure.getCode()) {
            case "FEISHU_INVALID_LINK", "FEISHU_TOO_LONG" -> HttpStatus.BAD_REQUEST;
            case "FEISHU_FORBIDDEN" -> HttpStatus.FORBIDDEN;
            case "FEISHU_NOT_CONFIGURED" -> HttpStatus.SERVICE_UNAVAILABLE;
            default -> HttpStatus.BAD_GATEWAY;
        };
        return jsonError(status, failure.getCode(), failure.getMessage());
    }

    private static ResponseEntity<Map<String, String>> jsonError(HttpStatus status, String code, String message) {
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .cacheControl(CacheControl.noStore())
                .body(Map.of("code", code, "message", message));
    }
}
