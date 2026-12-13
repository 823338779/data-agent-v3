package com.dataagent.app.config;

import com.dataagent.model.memory.MemoryReader;
import com.dataagent.runtime.prompt.MemoryContext;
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
    MemorySearchTool memorySearchTool(MemoryReader reader) {
        return new MemorySearchTool(reader);
    }

    @Bean
    @Scope(ConfigurableBeanFactory.SCOPE_PROTOTYPE)
    MemoryUpsertTool memoryUpsertTool(MemoryReader reader) {
        return new MemoryUpsertTool(reader);
    }

    @Bean
    @Scope(ConfigurableBeanFactory.SCOPE_PROTOTYPE)
    MemoryDeleteTool memoryDeleteTool(MemoryReader reader) {
        return new MemoryDeleteTool(reader);
    }

    @Bean
    MemoryContext memoryContext(MemoryReader reader) {
        return new MemoryContext(reader);
    }
}
