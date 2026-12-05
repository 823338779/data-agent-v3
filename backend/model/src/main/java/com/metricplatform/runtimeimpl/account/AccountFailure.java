package com.metricplatform.runtimeimpl.account;

/** 各层共用的账号业务错误，只携带可公开的状态与消息。 */
public class AccountFailure extends RuntimeException {
    private final int status;
    private final String code;

    public AccountFailure(int status, String code, String message) {
        super(message);
        this.status = status;
        this.code = code;
    }

    public int status() { return status; }
    public String code() { return code; }
}
