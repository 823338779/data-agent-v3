package com.dataagent.app.config;

import com.dataagent.model.ods.OdsProperties;
import com.dataagent.tool.ods.StarRocksConnections;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(OdsProperties.class)
public class OdsConfiguration {
    @Bean
    StarRocksConnections starRocksConnections(OdsProperties properties) {
        return new StarRocksConnections(properties.endpoints());
    }
}
