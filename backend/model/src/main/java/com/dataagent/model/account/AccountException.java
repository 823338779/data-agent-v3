package com.dataagent.model.account;

import lombok.Getter;
import lombok.experimental.Accessors;

/** 各层共用的账号业务错误，只携带可公开的状态与消息。 */
@Getter
@Accessors(fluent = true)
public class AccountException extends RuntimeException {
    private final int httpStatus;
    private final String code;

    public AccountException(int httpStatus, String code, String message) {
        super(message);
        this.httpStatus = httpStatus;
        this.code = code;
    }
}
