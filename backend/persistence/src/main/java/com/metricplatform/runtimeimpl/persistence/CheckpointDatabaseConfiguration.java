package com.metricplatform.runtimeimpl.persistence;

import org.apache.ibatis.mapping.DatabaseIdProvider;
import org.apache.ibatis.mapping.VendorDatabaseIdProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class CheckpointDatabaseConfiguration {
    @Bean
    DatabaseIdProvider databaseIdProvider() {
        return new VendorDatabaseIdProvider();
    }
}
