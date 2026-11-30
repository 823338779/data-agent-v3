package com.datagent.account;

import com.datagent.assets.PlatformBindingFailure;
import com.datagent.assets.PlatformBindingService;
import com.datagent.assets.PlatformBindingService.BindingView;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

/** 提供当前单用户账号的绑定元数据，令牌仅用于写请求。 */
@RestController
@RequestMapping(PlatformBindingController.PATH)
@RequiredArgsConstructor
class PlatformBindingController {
    static final String PATH = "/api/account/platform-binding";
    /** 当前账号的绑定服务。 */
    private final PlatformBindingService service;

    record Bind(String token, long expectedVersion) {
        private static final String DIAGNOSTIC = "Bind[expectedVersion=%d]";

        // Spring MVC 调试日志格式化请求对象时只显示版本。
        @Override public String toString() { return DIAGNOSTIC.formatted(expectedVersion); }
    }
    record Disconnect(long expectedVersion) {}

    @GetMapping
    ResponseEntity<BindingView> status() { return view(service.status()); }

    @PutMapping
    ResponseEntity<BindingView> bind(@RequestBody Bind input) {
        return view(service.bind(input.token(), input.expectedVersion()));
    }

    @DeleteMapping
    ResponseEntity<BindingView> disconnect(@RequestBody Disconnect input) {
        return view(service.disconnect(input.expectedVersion()));
    }

    private static ResponseEntity<BindingView> view(BindingView status) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(status);
    }
}

/** 服务端的公开错误代码用于区分平台凭据失效与 Agent 登录失效。 */
@RestControllerAdvice
class PlatformBindingErrors {
    record Error(String code, String message) {}

    @ExceptionHandler(PlatformBindingFailure.class)
    ResponseEntity<Error> handle(PlatformBindingFailure failure) {
        return ResponseEntity.status(failure.getStatusCode()).cacheControl(CacheControl.noStore())
                .body(new Error(failure.code(), failure.getReason()));
    }
}
