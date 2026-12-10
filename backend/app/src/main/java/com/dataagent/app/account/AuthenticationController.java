package com.dataagent.app.account;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

/** 注册只创建空账号；登录与退出由 Spring Security 处理。 */
@RestController
@RequestMapping("/api/auth")
public class AuthenticationController {
    public record RegistrationRequest(@NotNull String username, @NotNull String password) {
        @Override public String toString() { return "Registration[username=" + username + ", password=[REDACTED]]"; }
    }
    public record CsrfResponse(String token, String headerName) { }
    private final AccountService accountService;

    public AuthenticationController(AccountService accountService) { this.accountService = accountService; }

    @GetMapping("/csrf")
    public CsrfResponse csrf(CsrfToken csrf) { return new CsrfResponse(csrf.getToken(), csrf.getHeaderName()); }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    public AccountService.AccountProfileResponse register(@Valid @RequestBody RegistrationRequest request) {
        return accountService.register(request.username(), request.password());
    }

    @GetMapping("/me")
    public AccountService.AccountProfileResponse me(@AuthenticationPrincipal AccountPrincipal principal) {
        return new AccountService.AccountProfileResponse(principal.userId(), principal.getUsername());
    }
}
