package com.dataagent.app.account;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** HTTP 不接收 userId，所有账号归属取自已认证主体。 */
@RestController
public class AccountController {
    public record ConfigurationRequest(@NotBlank String repository, String token, @NotNull Long expectedVersion) {
        @Override public String toString() {
            return "ConfigurationRequest[repository=" + repository + ", token=[REDACTED], expectedVersion="
                    + expectedVersion + "]";
        }
    }
    private final AccountService accountService;

    public record PlatformTokenRequest(@NotBlank String token, @NotNull Long expectedVersion) {
        @Override public String toString() { return "PlatformTokenRequest[token=[REDACTED]]"; }
    }

    public AccountController(AccountService accountService) { this.accountService = accountService; }

    @GetMapping("/api/account/repository")
    public AccountService.RepositoryConfiguration configuration(@AuthenticationPrincipal AccountPrincipal principal) {
        return accountService.configuration(principal.userId());
    }

    @PutMapping("/api/account/repository")
    public AccountService.RepositoryConfiguration save(@AuthenticationPrincipal AccountPrincipal principal,
                                                       @Valid @RequestBody ConfigurationRequest request) {
        return accountService.saveConfiguration(principal.userId(), request.repository(), request.token(), request.expectedVersion());
    }

    @GetMapping("/api/account/repository/blockers")
    public List<AccountService.Blocker> blockers(@AuthenticationPrincipal AccountPrincipal principal) {
        return accountService.blockers(principal.userId());
    }

    @PutMapping("/api/account/metric-platform-token")
    public AccountService.RepositoryConfiguration savePlatformToken(@AuthenticationPrincipal AccountPrincipal principal,
            @Valid @RequestBody PlatformTokenRequest request) {
        return accountService.savePlatformToken(principal.userId(), request.token(), request.expectedVersion());
    }

    @DeleteMapping("/api/conversations/{sessionId}/git-draft")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void discard(@AuthenticationPrincipal AccountPrincipal principal, @PathVariable String sessionId) {
        accountService.discardDraft(principal.userId(), sessionId);
    }
}
