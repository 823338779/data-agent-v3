package com.datagent.account;

import com.datagent.assets.PlatformBindingService;
import com.datagent.persistence.mapper.AgentAccountMapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;

/** 为当前单用户部署建立业务接口的登录边界。 */
@Configuration
class OwnerSecurityConfig {
    static final String SESSION = "/api/auth/session";
    private static final String LOGIN = "/api/auth/login", LOGOUT = "/api/auth/logout";
    private static final String API = "/api/**", HEALTH = "/actuator/health", ROLE = "OWNER";

    @Bean
    PasswordEncoder ownerPasswordEncoder() { return new BCryptPasswordEncoder(); }

    @Bean
    UserDetailsService ownerAccount(AgentAccountMapper accounts) {
        return username -> {
            // 每次登录读取数据库，更新账号或密码哈希后，新登录立即使用当前值。
            String passwordHash = accounts.findPasswordHash(PlatformBindingService.ACCOUNT, username);
            if (passwordHash == null) throw new UsernameNotFoundException("Agent 账号不存在");
            return User.withUsername(username).password(passwordHash).roles(ROLE).build();
        };
    }

    @Bean
    SecurityFilterChain ownerSecurity(HttpSecurity http) throws Exception {
        return http.authorizeHttpRequests(access -> access
                        .requestMatchers(HttpMethod.GET, SESSION, HEALTH).permitAll()
                        .requestMatchers(HttpMethod.POST, LOGIN).permitAll()
                        .requestMatchers(API).hasRole(ROLE)
                        .anyRequest().permitAll())
                // 使用 Spring Security 会话、CSRF 和会话固定防护处理登录与写操作。
                .requestCache(cache -> cache.disable())
                .exceptionHandling(errors -> errors.authenticationEntryPoint((request, response, failure) ->
                        response.sendError(HttpServletResponse.SC_UNAUTHORIZED)))
                .formLogin(form -> form.loginPage(SESSION).loginProcessingUrl(LOGIN)
                        .successHandler((request, response, authentication) -> response.setStatus(HttpServletResponse.SC_NO_CONTENT))
                        .failureHandler((request, response, failure) -> response.setStatus(HttpServletResponse.SC_UNAUTHORIZED)))
                .logout(logout -> logout.logoutUrl(LOGOUT)
                        .logoutSuccessHandler((request, response, authentication) -> response.setStatus(HttpServletResponse.SC_NO_CONTENT)))
                .build();
    }
}
