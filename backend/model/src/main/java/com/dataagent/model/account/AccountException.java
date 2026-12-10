package com.dataagent.model.account;

/** 各层共用的账号业务错误，只携带可公开的状态与消息。 */
public class AccountException extends RuntimeException {
    private final int httpStatus;
    private final String code;

    public AccountException(int httpStatus, String code, String message) {
        super(message);
        this.httpStatus = httpStatus;
        this.code = code;
    }

    public int httpStatus() { return httpStatus; }
    public String code() { return code; }
}
