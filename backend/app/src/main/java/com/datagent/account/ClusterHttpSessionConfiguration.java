package com.datagent.account;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.session.jdbc.config.annotation.web.http.EnableJdbcHttpSession;
import org.springframework.session.web.http.DefaultCookieSerializer;

/** 启用共享 HTTP 会话的部署继续沿用原 Cookie 和 CSRF 协议。 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = "agent.cluster.enabled", havingValue = "true")
@EnableJdbcHttpSession
@EnableScheduling
class ClusterHttpSessionConfiguration {
    @Bean
    DefaultCookieSerializer cookieSerializer(@Value("${server.servlet.session.cookie.name}") String name,
            @Value("${server.servlet.session.cookie.secure:false}") boolean secure) {
        DefaultCookieSerializer cookie = new DefaultCookieSerializer();
        cookie.setCookieName(name);
        cookie.setUseSecureCookie(secure);
        return cookie;
    }
}
