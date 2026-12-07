package com.dataagent.app.account;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.dataagent.app.security.SecurityConfiguration;
import com.dataagent.app.api.ChatController;
import com.dataagent.app.api.ChatExceptionHandler;
import com.dataagent.app.api.ChatService;
import com.dataagent.model.account.AccountIdentity;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockServletContext;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.context.support.AnnotationConfigWebApplicationContext;
import org.springframework.web.servlet.config.annotation.EnableWebMvc;

import java.util.UUID;
import java.time.Instant;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers.springSecurity;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import static org.springframework.test.web.servlet.setup.MockMvcBuilders.webAppContextSetup;

class AccountSecurityTest {
    static final UUID USER = UUID.fromString("00000000-0000-0000-0000-000000000010");

    @Configuration
    @EnableWebMvc
    @Import({SecurityConfiguration.class, AuthenticationController.class, AccountController.class,
            AccountExceptionHandler.class, ChatController.class, ChatExceptionHandler.class})
    static class WebConfiguration {
        @Bean ChatService chatService() { return mock(ChatService.class); }
        @Bean PasswordEncoder passwordEncoder() { return new BCryptPasswordEncoder(4); }
        @Bean AccountService accountService() {
            AccountService accounts = mock(AccountService.class);
            when(accounts.register("alice", "pass")).thenReturn(new AccountService.Identity(USER, "alice"));
            when(accounts.configuration(USER)).thenReturn(new AccountService.RepositoryConfiguration(
                    "org/repo", true, false, 1, Instant.parse("2026-12-05T00:00:00Z")));
            when(accounts.savePlatformToken(USER, "personal-platform-token", 1)).thenReturn(
                    new AccountService.RepositoryConfiguration("org/repo", true, true, 2, Instant.EPOCH));
            return accounts;
        }
        @Bean UserDetailsService users(PasswordEncoder encoder) {
            String hash = encoder.encode("pass");
            return username -> {
                if (!"alice".equals(username)) throw new UsernameNotFoundException("not found");
                return new AccountPrincipal(USER, "alice", hash);
            };
        }
    }

    @Test
    void authenticationAndMutationsRequireSessionAndCsrfWithoutExposingSecrets() throws Exception {
        try (var app = new AnnotationConfigWebApplicationContext()) {
            app.setServletContext(new MockServletContext());
            app.register(WebConfiguration.class);
            app.refresh();
            MockMvc http = webAppContextSetup(app).apply(springSecurity()).build();
            http.perform(get("/api/auth/me")).andExpect(status().isUnauthorized())
                    .andExpect(jsonPath("$.code").value("AUTHENTICATION_REQUIRED"));
            http.perform(get("/api/config")).andExpect(status().isUnauthorized());
            http.perform(post("/api/auth/register").contentType("application/json")
                    .content("{\"username\":\"alice\",\"password\":\"pass\"}"))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("CSRF_INVALID"));
            http.perform(post("/api/auth/login").param("username", "alice").param("password", "pass"))
                    .andExpect(status().isForbidden());
            var csrfResult = http.perform(get("/api/auth/csrf")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.token").isString()).andExpect(jsonPath("$.headerName").isString())
                    .andExpect(header().string("Cache-Control", org.hamcrest.Matchers.containsString("no-store")))
                    .andReturn();
            var session = (MockHttpSession) csrfResult.getRequest().getSession(false);
            var csrfBody = new ObjectMapper().readTree(csrfResult.getResponse().getContentAsString());
            String csrfHeader = csrfBody.get("headerName").asText();
            String csrfToken = csrfBody.get("token").asText();
            String oldId = session.getId();
            http.perform(post("/api/auth/register").session(session).header(csrfHeader, csrfToken)
                    .contentType("application/json").content("{\"username\":\"alice\",\"password\":\"pass\"}"))
                    .andExpect(status().isCreated()).andExpect(jsonPath("$.username").value("alice"))
                    .andExpect(jsonPath("$.password").doesNotExist());
            http.perform(post("/api/auth/login").with(csrf()).param("username", "alice").param("password", "wrong"))
                    .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));
            http.perform(post("/api/auth/login").with(csrf()).param("username", "unknown").param("password", "wrong"))
                    .andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("INVALID_CREDENTIALS"));
            http.perform(post("/api/auth/login").session(session).header(csrfHeader, csrfToken)
                    .with(request -> {
                        request.setRequestedSessionId(session.getId());
                        request.setRequestedSessionIdValid(true);
                        return request;
                    })
                    .param("username", "alice").param("password", "pass"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.userId").value(USER.toString()))
                    .andExpect(jsonPath("$.username").value("alice"))
                    .andExpect(jsonPath("$.password").doesNotExist()).andExpect(jsonPath("$.passwordHash").doesNotExist());
            assertThat(session.getId()).isNotEqualTo(oldId);
            http.perform(get("/api/auth/me").session(session)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.userId").value(USER.toString()));
            http.perform(get("/api/account/repository").session(session)).andExpect(status().isOk())
                    .andExpect(jsonPath("$.repository").value("org/repo"))
                    .andExpect(jsonPath("$.tokenConfigured").value(true))
                    .andExpect(jsonPath("$.token").doesNotExist())
                    .andExpect(jsonPath("$.ciphertext").doesNotExist());
            http.perform(put("/api/account/metric-platform-token").session(session).with(csrf())
                    .contentType("application/json").content("""
                            {"token":"personal-platform-token","expectedVersion":1}
                            """))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.platformTokenConfigured").value(true))
                    .andExpect(jsonPath("$.configVersion").value(2)).andExpect(jsonPath("$.token").doesNotExist());
            http.perform(put("/api/account/repository").session(session).header(csrfHeader, csrfToken)
                    .contentType("application/json").content("{\"repository\":\"org/repo\",\"expectedVersion\":1}"))
                    .andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("CSRF_INVALID"));
            String rename = "/api/conversations/saved/title";
            http.perform(put(rename).with(csrf()).contentType("application/json")
                    .content("{\"title\":\"new\"}")).andExpect(status().isUnauthorized());
            http.perform(put(rename).session(session).contentType("application/json")
                    .content("{\"title\":\"new\"}")).andExpect(status().isForbidden());
            for (String invalid : new String[]{"{}", "{\"title\":\"   \"}", "{\"title\":\"A\\nB\"}",
                    "{\"title\":\"" + "a".repeat(101) + "\"}"}) {
                http.perform(put(rename).session(session).with(csrf()).contentType("application/json")
                        .content(invalid)).andExpect(status().isBadRequest());
            }
            http.perform(put(rename).session(session).with(csrf()).contentType("application/json")
                    .content("{\"title\":\" 新标题 \"}")).andExpect(status().isOk())
                    .andExpect(jsonPath("$.title").value("新标题"));
            verify(app.getBean(ChatService.class)).rename(new AccountIdentity(USER), "saved", "新标题");
            http.perform(post("/api/auth/logout").session(session)).andExpect(status().isForbidden());
            http.perform(post("/api/auth/logout").session(session).with(csrf())).andExpect(status().isNoContent());
            assertThat(session.isInvalid()).isTrue();
            http.perform(get("/api/auth/me")).andExpect(status().isUnauthorized());
        }
    }
}
