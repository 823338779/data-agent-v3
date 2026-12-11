package com.dataagent.app.security;

import com.dataagent.model.account.AccountPrincipal;
import com.dataagent.app.account.AccountService;
import com.dataagent.persistence.entity.UserAccountEntity;
import com.dataagent.persistence.service.UserAccountPersistenceService;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;

/** 登录按规范化用户名查找身份，不加载仓库凭据。 */
@Service
public class AccountUserDetailsService implements UserDetailsService {
    private final UserAccountPersistenceService userAccountPersistenceService;

    public AccountUserDetailsService(UserAccountPersistenceService userAccountPersistenceService) {
        this.userAccountPersistenceService = userAccountPersistenceService;
    }

    @Override
    public UserDetails loadUserByUsername(String username) {
        UserAccountEntity user = userAccountPersistenceService.findByUsername(AccountService.normalizeUsername(username))
                .orElseThrow(() -> new UsernameNotFoundException("用户名或密码错误。"));
        return new AccountPrincipal(user.getUserId(), user.getUsername(), user.getPasswordHash());
    }
}
