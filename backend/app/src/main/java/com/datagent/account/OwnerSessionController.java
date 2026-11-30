package com.datagent.account;

import java.security.Principal;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 由同源页面读取当前登录状态和本次会话的 CSRF 值。 */
@RestController
class OwnerSessionController {
    record Session(boolean authenticated, String csrfToken) {}

    @GetMapping(OwnerSecurityConfig.SESSION)
    ResponseEntity<Session> session(Principal principal, CsrfToken csrf) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new Session(principal != null, csrf.getToken()));
    }
}
