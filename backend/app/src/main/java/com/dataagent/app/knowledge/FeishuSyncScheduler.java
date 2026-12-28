package com.dataagent.app.knowledge;

import com.dataagent.model.knowledge.KnowledgeSyncTarget;
import com.dataagent.persistence.service.KnowledgeDocumentPersistenceService;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import javax.sql.DataSource;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Slf4j
@Component
@ConditionalOnProperty(prefix = "app.rag", name = "enabled", havingValue = "true", matchIfMissing = true)
public class FeishuSyncScheduler {
    private final DataSource dataSource;
    private final KnowledgeDocumentPersistenceService documents;
    private final FeishuKnowledgeService service;
    private final FeishuDocumentClient client;

    public FeishuSyncScheduler(DataSource dataSource, KnowledgeDocumentPersistenceService documents,
            FeishuKnowledgeService service, FeishuDocumentClient client) {
        this.dataSource = dataSource;
        this.documents = documents;
        this.service = service;
        this.client = client;
    }

    @Scheduled(cron = "0 0 3 * * *", zone = "Asia/Shanghai")
    public void syncDaily() {
        if (!client.configured()) {
            return;
        }
        // 整批只占用一个会话锁。每篇文档使用自己的事务，归还连接前必须在原会话解锁。
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            try (ResultSet result = statement.executeQuery("SELECT pg_try_advisory_lock(742013, 3)")) {
                result.next();
                if (!result.getBoolean(1)) {
                    return;
                }
            }
            try {
                syncDocuments();
            } finally {
                statement.execute("SELECT pg_advisory_unlock(742013, 3)");
            }
        } catch (SQLException failure) {
            log.error("飞书定时同步批次锁异常，SQLState={}", failure.getSQLState());
        }
    }

    private void syncDocuments() {
        int updated = 0;
        int unchanged = 0;
        int skipped = 0;
        int failed = 0;
        for (KnowledgeSyncTarget target : documents.listSyncTargets()) {
            try {
                switch (service.sync(target).outcome()) {
                    case UPDATED, REINDEXED -> updated++;
                    case UNCHANGED -> unchanged++;
                    case INDEX_FAILED -> failed++;
                }
            } catch (KnowledgeConflictException | KnowledgeNotFoundException skippedDocument) {
                skipped++;
            } catch (RuntimeException failure) {
                failed++;
                String reason = failure instanceof FeishuReadException read ? read.getCode() : failure.getClass().getSimpleName();
                log.warn("飞书文档 {} 定时同步失败，原因 {}", target.documentId(), reason);
            }
        }
        log.info("飞书定时同步完成，更新或修复 {}，无变化 {}，跳过 {}，失败 {}", updated, unchanged, skipped, failed);
    }
}
