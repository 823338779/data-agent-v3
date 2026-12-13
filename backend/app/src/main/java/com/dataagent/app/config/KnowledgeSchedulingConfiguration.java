package com.dataagent.app.config;

import com.dataagent.app.knowledge.FeishuDocumentClient;
import com.dataagent.app.knowledge.FeishuKnowledgeService;
import com.dataagent.app.knowledge.FeishuSyncScheduler;
import com.dataagent.persistence.service.KnowledgeDocumentPersistenceService;
import javax.sql.DataSource;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(prefix = "app.rag", name = "enabled", havingValue = "true", matchIfMissing = true)
public class KnowledgeSchedulingConfiguration {
    @Bean
    FeishuSyncScheduler feishuSyncScheduler(DataSource dataSource, KnowledgeDocumentPersistenceService documents,
            FeishuKnowledgeService service, FeishuDocumentClient client) {
        return new FeishuSyncScheduler(dataSource, documents, service, client);
    }
}
