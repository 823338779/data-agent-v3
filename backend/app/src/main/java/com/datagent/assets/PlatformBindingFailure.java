package com.datagent.assets;

import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/** 只携带可展示的本地诊断，防止上游响应和请求头进入错误回执。 */
public final class PlatformBindingFailure extends ResponseStatusException {
    public static final String REQUIRED = "PLATFORM_BINDING_REQUIRED", INVALID = "PLATFORM_TOKEN_INVALID";
    public static final String DENIED = "PLATFORM_ACCESS_DENIED", UNAVAILABLE = "PLATFORM_UNAVAILABLE";
    public static final String CONFLICT = "PLATFORM_BINDING_CONFLICT";
    /** 前端可据此决定打开账号设置或重新读取状态。 */
    private final String code;

    public PlatformBindingFailure(HttpStatus status, String code, String message) {
        super(status, message);
        this.code = code;
    }

    public String code() { return code; }

    static PlatformBindingFailure unavailable() {
        return new PlatformBindingFailure(HttpStatus.BAD_GATEWAY, UNAVAILABLE, "指标平台暂时不可用");
    }
}
