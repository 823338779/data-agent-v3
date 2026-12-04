package com.metricplatform.runtimeimpl.persistence;

import org.springframework.ai.session.DefaultSessionService;
import org.springframework.ai.session.SessionService;
import org.springframework.ai.session.jdbc.JdbcSessionRepository;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/** Spring AI 消息仓库与 MyBatis 使用同一个数据源和事务管理器。 */
@Configuration(proxyBeanMethods = false)
class SessionStorageConfiguration {
    @Bean
    JdbcSessionRepository jdbcSessionRepository(JdbcTemplate jdbc, PlatformTransactionManager transactionManager) {
        return JdbcSessionRepository.builder().jdbcTemplate(jdbc).transactionManager(transactionManager).build();
    }

    @Bean
    SessionService sessionService(JdbcSessionRepository repository) {
        return DefaultSessionService.builder().sessionRepository(repository).build();
    }
}
