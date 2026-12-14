package com.dataagent.app.config;

import com.dataagent.persistence.service.UserMemoryService;
import com.dataagent.runtime.hookImpl.MemoryContextHook;
import com.dataagent.tool.memory.MemoryDeleteTool;
import com.dataagent.tool.memory.MemorySearchTool;
import com.dataagent.tool.memory.MemoryUpsertTool;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Scope;

@Configuration(proxyBeanMethods = false)
public class MemoryConfiguration {
    @Bean
    @Scope(ConfigurableBeanFactory.SCOPE_PROTOTYPE)
    MemorySearchTool memorySearchTool(UserMemoryService userMemoryService) {
        return new MemorySearchTool(userMemoryService);
    }

    @Bean
    @Scope(ConfigurableBeanFactory.SCOPE_PROTOTYPE)
    MemoryUpsertTool memoryUpsertTool(UserMemoryService userMemoryService) {
        return new MemoryUpsertTool(userMemoryService);
    }

    @Bean
    @Scope(ConfigurableBeanFactory.SCOPE_PROTOTYPE)
    MemoryDeleteTool memoryDeleteTool(UserMemoryService userMemoryService) {
        return new MemoryDeleteTool(userMemoryService);
    }

    @Bean
    MemoryContextHook memoryContext(UserMemoryService userMemoryService) {
        return new MemoryContextHook(userMemoryService);
    }
}
