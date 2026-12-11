package com.dataagent.app.account;

import com.dataagent.model.account.RepositoryConfigurationBlockedException;
import com.dataagent.model.account.AccountException;

import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;

/** 账号业务异常只返回公开字段，配置阻塞携带当前用户的会话列表。 */
@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
public class AccountExceptionHandler {
    @ExceptionHandler(AccountException.class)
    public ResponseEntity<?> accountFailure(AccountException failure) {
        Object body = failure instanceof RepositoryConfigurationBlockedException blocked
                ? Map.of("code", blocked.code(), "message", blocked.getMessage(), "blockers", blocked.blockers())
                : Map.of("code", failure.code(), "message", failure.getMessage());
        return ResponseEntity.status(failure.httpStatus()).contentType(MediaType.APPLICATION_JSON)
                .cacheControl(CacheControl.noStore()).body(body);
    }
}
