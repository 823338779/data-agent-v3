package com.metricplatform.runtimeimpl.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.metricplatform.runtimeimpl.account.AccountPrincipal;
import com.metricplatform.runtimeimpl.account.AccountService;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configuration.EnableWebSecurity;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.csrf.CsrfException;

import java.io.IOException;
import java.util.Map;

/** 浏览器只使用 HttpSession；所有修改请求，包括登录注册，都验证 CSRF。 */
@Configuration
@EnableWebSecurity
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
public class SecurityConfiguration {
    private final ObjectMapper json = new ObjectMapper();

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http, UserDetailsService users,
                                                   PasswordEncoder passwords) throws Exception {
        DaoAuthenticationProvider provider = new DaoAuthenticationProvider(users);
        provider.setPasswordEncoder(passwords);
        http.authenticationProvider(provider)
                .authorizeHttpRequests(requests -> requests
                        .requestMatchers("/api/auth/csrf", "/api/auth/register", "/api/auth/login").permitAll()
                        .requestMatchers("/api/**").authenticated()
                        .anyRequest().permitAll())
                .requestCache(cache -> cache.disable())
                .exceptionHandling(errors -> errors
                        .authenticationEntryPoint((request, response, failure) ->
                                error(response, 401, "AUTHENTICATION_REQUIRED", "请先登录。"))
                        .accessDeniedHandler((request, response, failure) -> {
                            if (failure instanceof CsrfException) {
                                error(response, 403, "CSRF_INVALID", "安全校验已失效，请刷新后重试。");
                            } else {
                                error(response, 403, "ACCESS_DENIED", "无权执行该操作。");
                            }
                        }))
                .formLogin(login -> login.loginProcessingUrl("/api/auth/login")
                        .successHandler((request, response, authentication) -> {
                            AccountPrincipal principal = (AccountPrincipal) authentication.getPrincipal();
                            write(response, 200, new AccountService.Identity(principal.userId(), principal.getUsername()));
                        })
                        .failureHandler((request, response, failure) ->
                                error(response, 401, "INVALID_CREDENTIALS", "用户名或密码错误。")))
                .logout(logout -> logout.logoutUrl("/api/auth/logout")
                        .invalidateHttpSession(true).clearAuthentication(true).deleteCookies("JSESSIONID")
                        .logoutSuccessHandler((request, response, authentication) -> response.setStatus(204)));
        return http.build();
    }

    private void error(HttpServletResponse response, int status, String code, String message) throws IOException {
        write(response, status, Map.of("code", code, "message", message));
    }

    private void write(HttpServletResponse response, int status, Object body) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");
        response.setHeader("Cache-Control", "no-store");
        json.writeValue(response.getWriter(), body);
    }
}
