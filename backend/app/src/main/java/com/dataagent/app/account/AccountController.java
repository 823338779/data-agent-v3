package com.dataagent.app.account;

import com.dataagent.model.account.AccountPrincipal;
import com.dataagent.model.account.RepositoryConfigurationBlocker;
import com.dataagent.model.account.RepositoryConfigurationResponse;
import com.dataagent.model.account.PlatformTokenUpdateRequest;
import com.dataagent.model.account.RepositoryConfigurationRequest;
import com.dataagent.model.git.GitBranchesResponse;
import com.dataagent.model.git.GitCreateBranchRequest;
import com.dataagent.model.git.GitRepositoryBranch;
import jakarta.validation.Valid;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/** HTTP 不接收 userId，所有账号归属取自已认证主体。 */
@RestController
public class AccountController {
    private final AccountService accountService;

    public AccountController(AccountService accountService) { this.accountService = accountService; }

    @GetMapping("/api/account/repository")
    public RepositoryConfigurationResponse configuration(@AuthenticationPrincipal AccountPrincipal principal) {
        return accountService.configuration(principal.userId());
    }

    @PutMapping("/api/account/repository")
    public RepositoryConfigurationResponse save(@AuthenticationPrincipal AccountPrincipal principal,
                                                       @Valid @RequestBody RepositoryConfigurationRequest request) {
        return accountService.saveConfiguration(principal.userId(), request.repositoryInput(), request.giteaToken(), request.expectedConfigVersion());
    }

    @GetMapping("/api/account/repository/branches")
    public GitBranchesResponse branches(@AuthenticationPrincipal AccountPrincipal principal,
            @RequestParam(defaultValue = "1") int page) {
        return accountService.branches(principal.userId(), page);
    }

    @PostMapping("/api/account/repository/branches")
    @ResponseStatus(HttpStatus.CREATED)
    public GitRepositoryBranch createBranch(@AuthenticationPrincipal AccountPrincipal principal,
            @Valid @RequestBody GitCreateBranchRequest request) {
        return accountService.createBranch(principal.userId(), request);
    }

    @GetMapping("/api/account/repository/blockers")
    public List<RepositoryConfigurationBlocker> blockers(@AuthenticationPrincipal AccountPrincipal principal) {
        return accountService.blockers(principal.userId());
    }

    @PutMapping("/api/account/metric-platform-token")
    public RepositoryConfigurationResponse savePlatformToken(@AuthenticationPrincipal AccountPrincipal principal,
            @Valid @RequestBody PlatformTokenUpdateRequest request) {
        return accountService.savePlatformToken(principal.userId(), request.platformToken(), request.expectedConfigVersion());
    }

    @DeleteMapping("/api/conversations/{sessionId}/git-draft")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void discard(@AuthenticationPrincipal AccountPrincipal principal, @PathVariable String sessionId) {
        accountService.discardDraft(principal.userId(), sessionId);
    }
}
