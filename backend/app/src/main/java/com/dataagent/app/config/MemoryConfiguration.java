package com.dataagent.app.config;

import com.dataagent.model.memory.MemoryReader;
import com.dataagent.runtime.prompt.MemoryContext;
import com.dataagent.tool.memory.MemoryTool;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Scope;

@Configuration(proxyBeanMethods = false)
public class MemoryConfiguration {
    @Bean
    @Scope(ConfigurableBeanFactory.SCOPE_PROTOTYPE)
    MemoryTool memoryTool(MemoryReader reader) {
        return new MemoryTool(reader);
    }

    @Bean
    MemoryContext memoryContext() {
        return new MemoryContext();
    }
}
