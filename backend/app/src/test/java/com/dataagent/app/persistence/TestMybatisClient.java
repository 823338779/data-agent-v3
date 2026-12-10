package com.dataagent.app.persistence;

import javax.sql.DataSource;

import com.baomidou.mybatisplus.autoconfigure.ConfigurationCustomizer;
import com.baomidou.mybatisplus.autoconfigure.MybatisPlusAutoConfiguration;
import com.dataagent.persistence.UuidTypeHandler;
import com.dataagent.persistence.mapper.UserAccountMapper;
import com.dataagent.persistence.service.ChatCheckpointService;
import com.dataagent.persistence.service.ChatRunService;
import com.dataagent.persistence.service.ChatSessionService;
import com.dataagent.persistence.service.GitChangeSetService;
import com.dataagent.persistence.service.GitChangeSetStore;
import com.dataagent.persistence.service.GitFileChangeService;
import com.dataagent.persistence.service.HistoryMessageService;
import com.dataagent.persistence.service.MemoryStoreService;
import com.dataagent.persistence.service.UserAccountService;
import com.dataagent.persistence.service.UserRepositoryConfigService;
import com.dataagent.persistence.service.WorkflowStore;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/** 基于独立 DataSource 启动轻量 MyBatis-Plus Service 上下文，供测试跨连接或迁移阶段访问数据库。 */
public final class TestMybatisClient implements AutoCloseable {
    @Configuration
    @MapperScan(basePackageClasses = {UserAccountMapper.class, TestSqlMapper.class})
    static class MapperConfiguration { }

    private final AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();

    public TestMybatisClient(DataSource dataSource) {
        context.registerBean(DataSource.class, () -> dataSource);
        context.registerBean(DataSourceTransactionManager.class, () -> new DataSourceTransactionManager(dataSource));
        context.registerBean(ConfigurationCustomizer.class,
                () -> configuration -> configuration.setCallSettersOnNulls(true));
        context.register(MapperConfiguration.class, UuidTypeHandler.class, MybatisPlusAutoConfiguration.class,
                UserAccountService.class, UserRepositoryConfigService.class, ChatSessionService.class,
                ChatRunService.class, ChatCheckpointService.class, HistoryMessageService.class,
                GitFileChangeService.class, GitChangeSetService.class, GitChangeSetStore.class,
                MemoryStoreService.class, WorkflowStore.class);
        context.refresh();
    }

    public <T> T service(Class<T> serviceType) {
        return context.getBean(serviceType);
    }

    public TestSqlMapper sql() {
        return context.getBean(TestSqlMapper.class);
    }

    @Override
    public void close() {
        context.close();
    }
}
