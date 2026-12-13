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
import com.dataagent.model.knowledge.KnowledgeDocumentSource;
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

    /** 按知识库最近更新时间从新到旧返回摘要，保留尚无文档的知识库。 */
    public List<KnowledgeBaseSummary> listKnowledgeBases(UUID userId) {
        // 先查出当前账号所有未删除的知识库，确定列表范围和顺序。
        List<KnowledgeBaseEntity> bases = basePersistence.listByUser(userId);
        // 每个知识库对应一个 ID，按查询结果的大小预留空间。
        List<UUID> ids = new ArrayList<>(bases.size());
        // 遍历本次要展示的知识库，收集批量统计所需的 ID。
        for (KnowledgeBaseEntity base : bases) {
            // 用知识库主键关联文档表中的 knowledge_base_id。
            ids.add(base.getId());
        }
        // 一次统计各知识库的未删除文档数，避免逐个知识库查询。
        Map<UUID, Long> counts = documentPersistence.countByKnowledgeBaseIds(userId, ids);
        // 每个知识库生成一条摘要，按知识库数量预留空间。
        List<KnowledgeBaseSummary> summaries = new ArrayList<>(bases.size());
        // 按原查询顺序组装摘要，保留更新时间倒序。
        for (KnowledgeBaseEntity base : bases) {
            // 没有未删除文档的知识库不会出现在分组结果中，文档数按 0 处理。
            long docCount = counts.getOrDefault(base.getId(), 0L);
            // 将知识库基本信息和对应的文档数合并为一条列表记录。
            summaries.add(toBaseSummary(base, docCount));
        }
        // 当前账号没有知识库时，返回空列表。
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
        KnowledgeDocumentEntity entity = newDocument(userId, kbId, request.title().trim(), request.content());
        documentPersistence.insert(entity);
        return syncDocumentToElasticsearch(base, entity);
    }

    public KnowledgeDocumentDetail updateDocument(UUID userId, UUID kbId, UUID docId, SaveKnowledgeDocumentRequest request) {
        KnowledgeBaseEntity base = requireKnowledgeBase(userId, kbId);
        KnowledgeDocumentEntity existing = requireDocument(userId, kbId, docId);
        if (existing.getSourceType() != null) {
            throw new KnowledgeConflictException("绑定的文档只能从原文同步。");
        }
        setPendingContent(existing, request.title().trim(), request.content());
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
            log.warn("删除文档 {} 的 ES 分块失败，检索时将排除该文档：{}", docId, ex.getMessage());
        }
    }

    KnowledgeDocumentEntity newDocument(UUID userId, UUID kbId, String title, String content) {
        KnowledgeDocumentEntity entity = new KnowledgeDocumentEntity();
        entity.setId(UUID.randomUUID());
        entity.setUserId(userId);
        entity.setKnowledgeBaseId(kbId);
        setPendingContent(entity, title, content);
        return entity;
    }

    void setPendingContent(KnowledgeDocumentEntity entity, String title, String content) {
        entity.setTitle(title);
        entity.setContent(content);
        entity.setContentHash(sha256Hex(content));
        entity.setIndexStatus(KnowledgeIndexStatus.PENDING.name());
        entity.setChunkCount(0);
        entity.setIndexError(null);
    }

    KnowledgeDocumentDetail syncDocumentToElasticsearch(KnowledgeBaseEntity base, KnowledgeDocumentEntity entity) {
        UUID userId = entity.getUserId();
        UUID docId = entity.getId();
        try {
            List<KnowledgeChunk> chunks = chunker.chunk(
                    userId, base.getId(), base.getName(), docId, entity.getTitle(), entity.getContent(),
                    entity.getContentHash());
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
            String errorMessage = entity.getSourceType() == null
                    ? (ex.getMessage() == null ? ex.getClass().getSimpleName() : ex.getMessage())
                    : "向量服务或 Elasticsearch 索引失败，请重试。";
            log.warn("文档 {} 同步至 Elasticsearch 失败：{}", docId, errorMessage);
            documentPersistence.updateIndexState(docId, userId, KnowledgeIndexStatus.FAILED, 0, errorMessage, entity.getIndexedAt());
        }
        KnowledgeDocumentEntity latest = requireDocument(userId, base.getId(), docId);
        return toDocumentDetail(latest);
    }

    KnowledgeBaseEntity requireKnowledgeBase(UUID userId, UUID kbId) {
        return basePersistence.findByIdAndUser(kbId, userId)
                .orElseThrow(() -> new KnowledgeNotFoundException("知识库不存在：" + kbId));
    }

    KnowledgeDocumentEntity requireDocument(UUID userId, UUID kbId, UUID docId) {
        return documentPersistence.findByIdAndUser(docId, kbId, userId)
                .orElseThrow(() -> new KnowledgeNotFoundException("文档不存在：" + docId));
    }

    /** 将知识库实体和文档数转换为接口返回的摘要。 */
    private KnowledgeBaseSummary toBaseSummary(KnowledgeBaseEntity entity, long docCount) {
        // 只返回摘要所需的字段，省略账号和软删除信息。
        return new KnowledgeBaseSummary(
                // 知识库 ID，供后续查询该库的文档使用。
                entity.getId(),
                // 列表中展示的知识库名称。
                entity.getName(),
                // 知识库的用途说明。
                entity.getDescription(),
                // 该知识库中未删除的文档总数。
                docCount,
                // 列表排序使用的知识库自身更新时间。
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
                entity.getUpdatedAt(),
                source(entity));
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
                entity.getUpdatedAt(),
                source(entity));
    }

    private KnowledgeDocumentSource source(KnowledgeDocumentEntity entity) {
        return entity.getSourceType() == null ? null : new KnowledgeDocumentSource(
                entity.getSourceType(), entity.getSourceUrl(), entity.getReadError());
    }

    static String sha256Hex(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("SHA-256 不可用", ex);
        }
    }
}
