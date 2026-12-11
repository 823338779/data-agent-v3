package com.dataagent.app.api;

import com.dataagent.model.config.ExportStorageProperties;
import com.dataagent.persistence.service.ExportJobPersistenceService;
import com.dataagent.tool.export.ExportObjectStore;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class ExportControllerTestConfiguration {
    @Bean
    ExportObjectStore objectStore() {
        return new ExportControllerTestObjectStore();
    }

    @Bean
    ExportJobPersistenceService persistenceService() {
        return new ExportJobPersistenceService(null);
    }

    @Bean
    ExportStorageProperties storageProperties() {
        return new ExportStorageProperties();
    }
}
