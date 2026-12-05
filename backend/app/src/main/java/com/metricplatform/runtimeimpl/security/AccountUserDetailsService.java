package com.metricplatform.runtimeimpl.security;

import com.metricplatform.runtimeimpl.account.AccountPrincipal;
import com.metricplatform.runtimeimpl.account.AccountService;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.stereotype.Service;

import java.util.UUID;

/** 登录按规范化用户名查找身份，不加载仓库凭据。 */
@Service
public class AccountUserDetailsService implements UserDetailsService {
    private final JdbcTemplate jdbc;

    public AccountUserDetailsService(JdbcTemplate jdbc) { this.jdbc = jdbc; }

    @Override
    public UserDetails loadUserByUsername(String username) {
        var users = jdbc.query("SELECT user_id, username, password_hash FROM user_account WHERE username = ?",
                (row, index) -> new AccountPrincipal(row.getObject("user_id", UUID.class),
                        row.getString("username"), row.getString("password_hash")),
                AccountService.normalizeUsername(username));
        if (users.isEmpty()) throw new UsernameNotFoundException("用户名或密码错误。");
        return users.get(0);
    }
}
