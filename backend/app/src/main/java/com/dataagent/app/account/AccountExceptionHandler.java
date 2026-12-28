package com.dataagent.app.account;

import com.dataagent.model.account.RepositoryConfigurationBlockedException;
import com.dataagent.model.account.AccountException;
import com.dataagent.model.git.GitRepositoryException;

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
    @ExceptionHandler(GitRepositoryException.class)
    public ResponseEntity<?> repositoryFailure(GitRepositoryException failure) {
        int status = switch (failure.code()) {
            case "BRANCH_EXISTS", "REPOSITORY_MISMATCH" -> 409;
            case "BRANCH_FORBIDDEN" -> 403;
            case "BRANCH_NOT_FOUND" -> 404;
            case "REPOSITORY_UNAVAILABLE", "RESPONSE_TOO_LARGE" -> 502;
            default -> 400;
        };
        return accountFailure(new AccountException(status, failure.code(), failure.getMessage()));
    }

    @ExceptionHandler(AccountException.class)
    public ResponseEntity<?> accountFailure(AccountException failure) {
        Object body = failure instanceof RepositoryConfigurationBlockedException blocked
                ? Map.of("code", blocked.code(), "message", blocked.getMessage(), "blockers", blocked.blockers())
                : Map.of("code", failure.code(), "message", failure.getMessage());
        return ResponseEntity.status(failure.httpStatus()).contentType(MediaType.APPLICATION_JSON)
                .cacheControl(CacheControl.noStore()).body(body);
    }
}
