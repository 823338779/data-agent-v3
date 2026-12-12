package com.dataagent.persistence.service;

import com.dataagent.model.knowledge.KnowledgeBaseDocumentCountRow;
import com.dataagent.persistence.entity.KnowledgeBaseEntity;
import com.dataagent.persistence.entity.KnowledgeDocumentEntity;
import com.dataagent.persistence.mapper.KnowledgeBaseMapper;
import com.dataagent.persistence.mapper.KnowledgeDocumentMapper;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

final class InMemoryKnowledgeStore {
    private final Map<UUID, KnowledgeBaseEntity> bases = new HashMap<>();
    private final Map<UUID, KnowledgeDocumentEntity> documents = new HashMap<>();

    KnowledgeBaseMapper knowledgeBaseMapper() {
        return (KnowledgeBaseMapper) Proxy.newProxyInstance(
                KnowledgeBaseMapper.class.getClassLoader(),
                new Class<?>[]{KnowledgeBaseMapper.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "insert" -> {
                        KnowledgeBaseEntity entity = (KnowledgeBaseEntity) args[0];
                        Instant now = Instant.now();
                        if (entity.getCreatedAt() == null) {
                            entity.setCreatedAt(now);
                        }
                        if (entity.getUpdatedAt() == null) {
                            entity.setUpdatedAt(now);
                        }
                        entity.setDeleted(Boolean.FALSE);
                        bases.put(entity.getId(), entity);
                        yield 1;
                    }
                    case "listByUser" -> {
                        UUID userId = (UUID) args[0];
                        yield bases.values().stream()
                                .filter(kb -> userId.equals(kb.getUserId()) && !Boolean.TRUE.equals(kb.getDeleted()))
                                .sorted(Comparator.comparing(KnowledgeBaseEntity::getUpdatedAt).reversed())
                                .toList();
                    }
                    case "findByIdAndUser" -> {
                        UUID id = (UUID) args[0];
                        UUID userId = (UUID) args[1];
                        KnowledgeBaseEntity found = bases.get(id);
                        yield found != null && userId.equals(found.getUserId()) && !Boolean.TRUE.equals(found.getDeleted())
                                ? found : null;
                    }
                    case "listActiveIdsByUser" -> {
                        UUID userId = (UUID) args[0];
                        yield bases.values().stream()
                                .filter(kb -> userId.equals(kb.getUserId()) && !Boolean.TRUE.equals(kb.getDeleted()))
                                .map(KnowledgeBaseEntity::getId)
                                .toList();
                    }
                    case "countByName" -> {
                        UUID userId = (UUID) args[0];
                        String name = (String) args[1];
                        UUID excludeId = (UUID) args[2];
                        yield bases.values().stream()
                                .filter(kb -> userId.equals(kb.getUserId()) && !Boolean.TRUE.equals(kb.getDeleted()))
                                .filter(kb -> kb.getName() != null && kb.getName().equalsIgnoreCase(name))
                                .filter(kb -> excludeId == null || !excludeId.equals(kb.getId()))
                                .count();
                    }
                    case "updateOwned" -> {
                        UUID id = (UUID) args[0];
                        UUID userId = (UUID) args[1];
                        KnowledgeBaseEntity found = bases.get(id);
                        if (found == null || !userId.equals(found.getUserId()) || Boolean.TRUE.equals(found.getDeleted())) {
                            yield 0;
                        }
                        found.setName((String) args[2]);
                        found.setDescription((String) args[3]);
                        found.setUpdatedAt(Instant.now());
                        yield 1;
                    }
                    case "softDeleteOwned" -> {
                        UUID id = (UUID) args[0];
                        UUID userId = (UUID) args[1];
                        KnowledgeBaseEntity found = bases.get(id);
                        if (found == null || !userId.equals(found.getUserId()) || Boolean.TRUE.equals(found.getDeleted())) {
                            yield 0;
                        }
                        found.setDeleted(Boolean.TRUE);
                        found.setDeletedAt(Instant.now());
                        yield 1;
                    }
                    default -> throw new UnsupportedOperationException("Unsupported method: " + method.getName());
                });
    }

    @SuppressWarnings("unchecked")
    KnowledgeDocumentMapper knowledgeDocumentMapper() {
        return (KnowledgeDocumentMapper) Proxy.newProxyInstance(
                KnowledgeDocumentMapper.class.getClassLoader(),
                new Class<?>[]{KnowledgeDocumentMapper.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "insert" -> {
                        KnowledgeDocumentEntity entity = (KnowledgeDocumentEntity) args[0];
                        Instant now = Instant.now();
                        if (entity.getCreatedAt() == null) {
                            entity.setCreatedAt(now);
                        }
                        if (entity.getUpdatedAt() == null) {
                            entity.setUpdatedAt(now);
                        }
                        entity.setDeleted(Boolean.FALSE);
                        documents.put(entity.getId(), entity);
                        yield 1;
                    }
                    case "listSummariesByKnowledgeBase" -> {
                        UUID userId = (UUID) args[0];
                        UUID kbId = (UUID) args[1];
                        yield documents.values().stream()
                                .filter(doc -> userId.equals(doc.getUserId())
                                        && kbId.equals(doc.getKnowledgeBaseId())
                                        && !Boolean.TRUE.equals(doc.getDeleted()))
                                .sorted(Comparator.comparing(KnowledgeDocumentEntity::getUpdatedAt).reversed())
                                .toList();
                    }
                    case "findByIdAndUser" -> {
                        UUID id = (UUID) args[0];
                        UUID kbId = (UUID) args[1];
                        UUID userId = (UUID) args[2];
                        KnowledgeDocumentEntity found = documents.get(id);
                        yield found != null && kbId.equals(found.getKnowledgeBaseId())
                                && userId.equals(found.getUserId()) && !Boolean.TRUE.equals(found.getDeleted())
                                ? found : null;
                    }
                    case "countByKnowledgeBaseIds" -> {
                        UUID userId = (UUID) args[0];
                        Collection<UUID> kbIds = (Collection<UUID>) args[1];
                        Map<UUID, Long> counts = new HashMap<>();
                        for (KnowledgeDocumentEntity doc : documents.values()) {
                            if (userId.equals(doc.getUserId()) && !Boolean.TRUE.equals(doc.getDeleted())
                                    && kbIds.contains(doc.getKnowledgeBaseId())) {
                                counts.merge(doc.getKnowledgeBaseId(), 1L, Long::sum);
                            }
                        }
                        yield counts.entrySet().stream().map(entry -> {
                            KnowledgeBaseDocumentCountRow row = new KnowledgeBaseDocumentCountRow();
                            row.setKnowledgeBaseId(entry.getKey());
                            row.setDocCount(entry.getValue());
                            return row;
                        }).toList();
                    }
                    case "findActiveIds" -> {
                        UUID userId = (UUID) args[0];
                        Collection<UUID> docIds = (Collection<UUID>) args[1];
                        yield documents.values().stream()
                                .filter(doc -> userId.equals(doc.getUserId()) && !Boolean.TRUE.equals(doc.getDeleted()))
                                .map(KnowledgeDocumentEntity::getId)
                                .filter(docIds::contains)
                                .toList();
                    }
                    case "updateContentAndStatus" -> {
                        UUID id = (UUID) args[0];
                        UUID kbId = (UUID) args[1];
                        UUID userId = (UUID) args[2];
                        KnowledgeDocumentEntity found = documents.get(id);
                        if (found == null || !kbId.equals(found.getKnowledgeBaseId())
                                || !userId.equals(found.getUserId()) || Boolean.TRUE.equals(found.getDeleted())) {
                            yield 0;
                        }
                        found.setTitle((String) args[3]);
                        found.setContent((String) args[4]);
                        found.setContentHash((String) args[5]);
                        found.setIndexStatus((String) args[6]);
                        found.setChunkCount((Integer) args[7]);
                        found.setIndexError((String) args[8]);
                        found.setUpdatedAt(Instant.now());
                        yield 1;
                    }
                    case "updateIndexState" -> {
                        UUID id = (UUID) args[0];
                        UUID userId = (UUID) args[1];
                        KnowledgeDocumentEntity found = documents.get(id);
                        if (found == null || !userId.equals(found.getUserId()) || Boolean.TRUE.equals(found.getDeleted())) {
                            yield 0;
                        }
                        found.setIndexStatus((String) args[2]);
                        found.setChunkCount((Integer) args[3]);
                        found.setIndexError((String) args[4]);
                        found.setIndexedAt((Instant) args[5]);
                        found.setUpdatedAt(Instant.now());
                        yield 1;
                    }
                    case "softDeleteOwned" -> {
                        UUID id = (UUID) args[0];
                        UUID kbId = (UUID) args[1];
                        UUID userId = (UUID) args[2];
                        KnowledgeDocumentEntity found = documents.get(id);
                        if (found == null || !kbId.equals(found.getKnowledgeBaseId())
                                || !userId.equals(found.getUserId()) || Boolean.TRUE.equals(found.getDeleted())) {
                            yield 0;
                        }
                        found.setDeleted(Boolean.TRUE);
                        found.setDeletedAt(Instant.now());
                        yield 1;
                    }
                    case "softDeleteByKnowledgeBase" -> {
                        UUID kbId = (UUID) args[0];
                        UUID userId = (UUID) args[1];
                        int count = 0;
                        for (KnowledgeDocumentEntity doc : documents.values()) {
                            if (kbId.equals(doc.getKnowledgeBaseId()) && userId.equals(doc.getUserId())
                                    && !Boolean.TRUE.equals(doc.getDeleted())) {
                                doc.setDeleted(Boolean.TRUE);
                                doc.setDeletedAt(Instant.now());
                                count++;
                            }
                        }
                        yield count;
                    }
                    default -> throw new UnsupportedOperationException("Unsupported method: " + method.getName());
                });
    }
}
