package com.dataagent.app;

import com.dataagent.persistence.mapper.UserAccountMapper;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

/** 聊天 API 和 PostgreSQL 会话存储的 Spring Boot 启动入口。 */
@SpringBootApplication(scanBasePackages = "com.dataagent")
@MapperScan(basePackageClasses = UserAccountMapper.class)
public class RuntimeImplApplication {

    public static void main(String[] args) {
        SpringApplication.run(RuntimeImplApplication.class, args);
    }

}
