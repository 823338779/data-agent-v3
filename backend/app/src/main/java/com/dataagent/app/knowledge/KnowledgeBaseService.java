package com.dataagent.app.knowledge;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import com.dataagent.model.knowledge.CreateKnowledgeBaseRequest;
import com.dataagent.model.knowledge.KnowledgeBaseSummary;
import com.dataagent.model.knowledge.KnowledgeCatalogProvider;
import com.dataagent.model.knowledge.KnowledgeChunk;
import com.dataagent.model.knowledge.KnowledgeDocumentDetail;
import com.dataagent.model.knowledge.KnowledgeDocumentSummary;
import com.dataagent.model.knowledge.KnowledgeIndexStatus;
import com.dataagent.model.knowledge.SaveKnowledgeDocumentRequest;
import com.dataagent.model.knowledge.UpdateKnowledgeBaseRequest;
import com.dataagent.persistence.entity.KnowledgeBaseEntity;
import com.dataagent.persistence.entity.KnowledgeDocumentEntity;
import com.dataagent.persistence.service.KnowledgeBasePersistenceService;
import com.dataagent.persistence.service.KnowledgeDocumentPersistenceService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;

/** 知识库与 Markdown 文档业务服务，负责 PostgreSQL 持久化与 Elasticsearch 同步。 */
@Slf4j
@Service
@ConditionalOnProperty(prefix = "app.rag", name = "enabled", havingValue = "true", matchIfMissing = true)
public class KnowledgeBaseService implements KnowledgeCatalogProvider {

    private final KnowledgeBasePersistenceService basePersistence;
    private final KnowledgeDocumentPersistenceService documentPersistence;
    private final MarkdownDocumentChunker chunker;
    private final EmbeddingClient embeddingClient;
    private final KnowledgeIndexStore indexStore;

    public KnowledgeBaseService(KnowledgeBasePersistenceService basePersistence,
            KnowledgeDocumentPersistenceService documentPersistence,
            MarkdownDocumentChunker chunker,
            EmbeddingClient embeddingClient,
            KnowledgeIndexStore indexStore) {
        this.basePersistence = basePersistence;
        this.documentPersistence = documentPersistence;
        this.chunker = chunker;
        this.embeddingClient = embeddingClient;
        this.indexStore = indexStore;
    }

    @Override
    public List<KnowledgeBaseSummary> listCatalog(UUID userId) {
        return listKnowledgeBases(userId);
    }

    public List<KnowledgeBaseSummary> listKnowledgeBases(UUID userId) {
        List<KnowledgeBaseEntity> bases = basePersistence.listByUser(userId);
        List<UUID> ids = new ArrayList<>(bases.size());
        for (KnowledgeBaseEntity base : bases) {
            ids.add(base.getId());
        }
        Map<UUID, Long> counts = documentPersistence.countByKnowledgeBaseIds(userId, ids);
        List<KnowledgeBaseSummary> summaries = new ArrayList<>(bases.size());
        for (KnowledgeBaseEntity base : bases) {
            long docCount = counts.getOrDefault(base.getId(), 0L);
            summaries.add(toBaseSummary(base, docCount));
        }
        return summaries;
    }

    public KnowledgeBaseSummary createKnowledgeBase(UUID userId, CreateKnowledgeBaseRequest request) {
        String name = request.name().trim();
        String description = request.description() == null ? "" : request.description().trim();
        if (basePersistence.existsNameForUser(userId, name, null)) {
            throw new KnowledgeConflictException("知识库名称已存在：" + name);
        }
        KnowledgeBaseEntity entity = new KnowledgeBaseEntity();
        entity.setId(UUID.randomUUID());
        entity.setUserId(userId);
        entity.setName(name);
        entity.setDescription(description);
        basePersistence.insert(entity);
        KnowledgeBaseEntity saved = basePersistence.findByIdAndUser(entity.getId(), userId).orElse(entity);
        return toBaseSummary(saved, 0L);
    }

    public KnowledgeBaseSummary updateKnowledgeBase(UUID userId, UUID kbId, UpdateKnowledgeBaseRequest request) {
        KnowledgeBaseEntity existing = requireKnowledgeBase(userId, kbId);
        String name = request.name().trim();
        String description = request.description() == null ? "" : request.description().trim();
        if (basePersistence.existsNameForUser(userId, name, kbId)) {
            throw new KnowledgeConflictException("知识库名称已存在：" + name);
        }
        existing.setName(name);
        existing.setDescription(description);
        basePersistence.update(existing);
        KnowledgeBaseEntity updated = requireKnowledgeBase(userId, kbId);
        Map<UUID, Long> counts = documentPersistence.countByKnowledgeBaseIds(userId, List.of(kbId));
        return toBaseSummary(updated, counts.getOrDefault(kbId, 0L));
    }

    public void deleteKnowledgeBase(UUID userId, UUID kbId) {
        requireKnowledgeBase(userId, kbId);
        documentPersistence.softDeleteByKnowledgeBase(kbId, userId);
        basePersistence.softDelete(kbId, userId);
        try {
            indexStore.deleteByKnowledgeBase(userId, kbId);
        } catch (RuntimeException ex) {
            log.warn("删除知识库 {} 的 ES 分块失败，已通过 PG 软删除兜底：{}", kbId, ex.getMessage());
        }
    }

    public List<KnowledgeDocumentSummary> listDocuments(UUID userId, UUID kbId) {
        requireKnowledgeBase(userId, kbId);
        List<KnowledgeDocumentEntity> entities = documentPersistence.listByKnowledgeBase(userId, kbId);
        List<KnowledgeDocumentSummary> summaries = new ArrayList<>(entities.size());
        for (KnowledgeDocumentEntity entity : entities) {
            summaries.add(toDocumentSummary(entity));
        }
        return summaries;
    }

    public KnowledgeDocumentDetail getDocument(UUID userId, UUID kbId, UUID docId) {
        requireKnowledgeBase(userId, kbId);
        KnowledgeDocumentEntity entity = requireDocument(userId, kbId, docId);
        return toDocumentDetail(entity);
    }

    public KnowledgeDocumentDetail createDocument(UUID userId, UUID kbId, SaveKnowledgeDocumentRequest request) {
        KnowledgeBaseEntity base = requireKnowledgeBase(userId, kbId);
        String title = request.title().trim();
        String content = request.content();
        KnowledgeDocumentEntity entity = new KnowledgeDocumentEntity();
        entity.setId(UUID.randomUUID());
        entity.setUserId(userId);
        entity.setKnowledgeBaseId(kbId);
        entity.setTitle(title);
        entity.setContent(content);
        entity.setContentHash(sha256Hex(content));
        entity.setIndexStatus(KnowledgeIndexStatus.PENDING.name());
        entity.setChunkCount(0);
        entity.setIndexError(null);
        documentPersistence.insert(entity);
        return syncDocumentToElasticsearch(base, entity);
    }

    public KnowledgeDocumentDetail updateDocument(UUID userId, UUID kbId, UUID docId, SaveKnowledgeDocumentRequest request) {
        KnowledgeBaseEntity base = requireKnowledgeBase(userId, kbId);
        KnowledgeDocumentEntity existing = requireDocument(userId, kbId, docId);
        String title = request.title().trim();
        String content = request.content();
        String contentHash = sha256Hex(content);
        if (title.equals(existing.getTitle())
                && contentHash.equals(existing.getContentHash())
                && KnowledgeIndexStatus.INDEXED.name().equals(existing.getIndexStatus())) {
            return toDocumentDetail(existing);
        }
        existing.setTitle(title);
        existing.setContent(content);
        existing.setContentHash(contentHash);
        existing.setIndexStatus(KnowledgeIndexStatus.PENDING.name());
        existing.setIndexError(null);
        documentPersistence.update(existing);
        return syncDocumentToElasticsearch(base, existing);
    }

    public void deleteDocument(UUID userId, UUID kbId, UUID docId) {
        requireKnowledgeBase(userId, kbId);
        requireDocument(userId, kbId, docId);
        documentPersistence.softDelete(docId, kbId, userId);
        try {
            indexStore.deleteByDocument(userId, docId);
        } catch (RuntimeException ex) {
            log.warn("删除文档 {} 的 ES 分块失败，已通过 PG 软删除兜底：{}", docId, ex.getMessage());
        }
    }

    public KnowledgeDocumentDetail reindexDocument(UUID userId, UUID kbId, UUID docId) {
        KnowledgeBaseEntity base = requireKnowledgeBase(userId, kbId);
        KnowledgeDocumentEntity entity = requireDocument(userId, kbId, docId);
        return syncDocumentToElasticsearch(base, entity);
    }

    private KnowledgeDocumentDetail syncDocumentToElasticsearch(KnowledgeBaseEntity base, KnowledgeDocumentEntity entity) {
        UUID userId = entity.getUserId();
        UUID docId = entity.getId();
        try {
            List<KnowledgeChunk> chunks = chunker.chunk(
                    userId, base.getId(), base.getName(), docId, entity.getTitle(), entity.getContent());
            if (chunks.isEmpty()) {
                indexStore.replaceDocumentChunks(userId, docId, List.of(), List.of());
            } else {
                List<String> embeddingInputs = new ArrayList<>(chunks.size());
                for (KnowledgeChunk chunk : chunks) {
                    embeddingInputs.add(chunker.embeddingInput(chunk));
                }
                List<float[]> vectors = embeddingClient.embed(embeddingInputs);
                indexStore.replaceDocumentChunks(userId, docId, chunks, vectors);
            }
            Instant indexedAt = Instant.now();
            documentPersistence.updateIndexState(docId, userId, KnowledgeIndexStatus.INDEXED, chunks.size(), null, indexedAt);
        } catch (RuntimeException ex) {
            String errorMessage = ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage();
            log.warn("文档 {} 同步至 Elasticsearch 失败：{}", docId, errorMessage);
            documentPersistence.updateIndexState(docId, userId, KnowledgeIndexStatus.FAILED, 0, errorMessage, entity.getIndexedAt());
        }
        KnowledgeDocumentEntity latest = requireDocument(userId, base.getId(), docId);
        return toDocumentDetail(latest);
    }

    private KnowledgeBaseEntity requireKnowledgeBase(UUID userId, UUID kbId) {
        return basePersistence.findByIdAndUser(kbId, userId)
                .orElseThrow(() -> new KnowledgeNotFoundException("知识库不存在：" + kbId));
    }

    private KnowledgeDocumentEntity requireDocument(UUID userId, UUID kbId, UUID docId) {
        return documentPersistence.findByIdAndUser(docId, kbId, userId)
                .orElseThrow(() -> new KnowledgeNotFoundException("文档不存在：" + docId));
    }

    private KnowledgeBaseSummary toBaseSummary(KnowledgeBaseEntity entity, long docCount) {
        return new KnowledgeBaseSummary(
                entity.getId(),
                entity.getName(),
                entity.getDescription(),
                docCount,
                entity.getUpdatedAt());
    }

    private KnowledgeDocumentSummary toDocumentSummary(KnowledgeDocumentEntity entity) {
        return new KnowledgeDocumentSummary(
                entity.getId(),
                entity.getKnowledgeBaseId(),
                entity.getTitle(),
                KnowledgeIndexStatus.valueOf(entity.getIndexStatus()),
                entity.getChunkCount() == null ? 0 : entity.getChunkCount(),
                entity.getIndexError(),
                entity.getIndexedAt(),
                entity.getUpdatedAt());
    }

    private KnowledgeDocumentDetail toDocumentDetail(KnowledgeDocumentEntity entity) {
        return new KnowledgeDocumentDetail(
                entity.getId(),
                entity.getKnowledgeBaseId(),
                entity.getTitle(),
                entity.getContent(),
                KnowledgeIndexStatus.valueOf(entity.getIndexStatus()),
                entity.getChunkCount() == null ? 0 : entity.getChunkCount(),
                entity.getIndexError(),
                entity.getIndexedAt(),
                entity.getUpdatedAt());
    }

    private static String sha256Hex(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }
}
