package com.metricplatform.runtimeimpl;

import com.metricplatform.runtimeimpl.persistence.PostgresSaver;
import com.metricplatform.runtimeimpl.persistence.Saver;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;

/** 验证旧配置名下 Spring 仍装配 PostgreSQL 会话存储。 */
@SpringBootTest
@ActiveProfiles("memory")
class RuntimeImplApplicationTests extends PostgresSupport {

    @Test
    void usesPostgresEvenWithTheFormerMemoryProfile(@Autowired Saver saver) {
        assertThat(saver).isInstanceOf(PostgresSaver.class);
    }

}
