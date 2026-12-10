package com.dataagent.app.account;

import jakarta.validation.Valid;
import com.fasterxml.jackson.annotation.JsonProperty;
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
    public record RepositoryConfigurationRequest(@NotBlank @JsonProperty("repository") String repositoryInput, @JsonProperty("token") String giteaToken, @NotNull @JsonProperty("expectedVersion") Long expectedConfigVersion) {
        @Override public String toString() {
            return "RepositoryConfigurationRequest[repository=" + repositoryInput + ", token=[REDACTED], expectedVersion="
                    + expectedConfigVersion + "]";
        }
    }
    private final AccountService accountService;

    public record PlatformTokenUpdateRequest(@NotBlank @JsonProperty("token") String platformToken, @NotNull @JsonProperty("expectedVersion") Long expectedConfigVersion) {
        @Override public String toString() { return "PlatformTokenUpdateRequest[token=[REDACTED]]"; }
    }

    public AccountController(AccountService accountService) { this.accountService = accountService; }

    @GetMapping("/api/account/repository")
    public AccountService.RepositoryConfigurationResponse configuration(@AuthenticationPrincipal AccountPrincipal principal) {
        return accountService.configuration(principal.userId());
    }

    @PutMapping("/api/account/repository")
    public AccountService.RepositoryConfigurationResponse save(@AuthenticationPrincipal AccountPrincipal principal,
                                                       @Valid @RequestBody RepositoryConfigurationRequest request) {
        return accountService.saveConfiguration(principal.userId(), request.repositoryInput(), request.giteaToken(), request.expectedConfigVersion());
    }

    @GetMapping("/api/account/repository/blockers")
    public List<AccountService.RepositoryConfigurationBlocker> blockers(@AuthenticationPrincipal AccountPrincipal principal) {
        return accountService.blockers(principal.userId());
    }

    @PutMapping("/api/account/metric-platform-token")
    public AccountService.RepositoryConfigurationResponse savePlatformToken(@AuthenticationPrincipal AccountPrincipal principal,
            @Valid @RequestBody PlatformTokenUpdateRequest request) {
        return accountService.savePlatformToken(principal.userId(), request.platformToken(), request.expectedConfigVersion());
    }

    @DeleteMapping("/api/conversations/{sessionId}/git-draft")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void discard(@AuthenticationPrincipal AccountPrincipal principal, @PathVariable String sessionId) {
        accountService.discardDraft(principal.userId(), sessionId);
    }
}
