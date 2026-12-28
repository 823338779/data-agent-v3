package com.dataagent.app.config;

import com.dataagent.model.ods.OdsProperties;
import com.dataagent.tool.ods.OdsQueryRunner;
import com.dataagent.tool.ods.OdsSourceResolver;
import com.dataagent.tool.ods.OdsDescribeTableTool;
import com.dataagent.tool.ods.OdsListTablesTool;
import com.dataagent.tool.ods.OdsQuerySqlTool;
import com.dataagent.tool.ods.OdsReceiptWriter;
import com.dataagent.tool.ods.OdsSqlPolicy;
import com.dataagent.tool.ods.StarRocksCatalog;
import com.dataagent.tool.ods.StarRocksConnections;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(OdsProperties.class)
public class OdsConfiguration {
    @Bean
    OdsListTablesTool odsListTablesTool(OdsSourceResolver sources, StarRocksConnections connections,
            OdsReceiptWriter writer, StarRocksCatalog catalog) {
        return new OdsListTablesTool(sources, connections, writer, catalog);
    }

    @Bean
    OdsDescribeTableTool odsDescribeTableTool(OdsSourceResolver sources, StarRocksConnections connections,
            OdsReceiptWriter writer, StarRocksCatalog catalog) {
        return new OdsDescribeTableTool(sources, connections, writer, catalog);
    }

    @Bean
    OdsQuerySqlTool odsQuerySqlTool(OdsSourceResolver sources, StarRocksConnections connections,
            OdsReceiptWriter writer, StarRocksCatalog catalog, OdsSqlPolicy policy, OdsQueryRunner runner) {
        return new OdsQuerySqlTool(sources, connections, writer, catalog, policy, runner);
    }

    @Bean
    OdsQueryRunner odsQueryRunner() {
        return new OdsQueryRunner();
    }

    @Bean
    OdsReceiptWriter odsReceiptWriter() {
        return new OdsReceiptWriter();
    }

    @Bean
    OdsSqlPolicy odsSqlPolicy() {
        return new OdsSqlPolicy();
    }

    @Bean
    StarRocksCatalog starRocksCatalog() {
        return new StarRocksCatalog();
    }

    @Bean
    StarRocksConnections starRocksConnections(OdsProperties properties) {
        return new StarRocksConnections(properties.endpoints());
    }
}
