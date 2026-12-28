package com.dataagent.persistence.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.conditions.AbstractWrapper;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.dataagent.model.knowledge.KnowledgeBaseDocumentCountRow;
import com.dataagent.persistence.entity.KnowledgeBaseEntity;
import com.dataagent.persistence.entity.KnowledgeDocumentEntity;
import com.dataagent.persistence.mapper.KnowledgeBaseMapper;
import com.dataagent.persistence.mapper.KnowledgeDocumentMapper;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.builder.MapperBuilderAssistant;

final class InMemoryKnowledgeStore {
    static {
        MybatisConfiguration configuration = new MybatisConfiguration();
        configuration.getTypeHandlerRegistry().register(UUID.class, new com.dataagent.persistence.UuidTypeHandler());
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(configuration, "");
        TableInfoHelper.initTableInfo(assistant, KnowledgeBaseEntity.class);
        TableInfoHelper.initTableInfo(assistant, KnowledgeDocumentEntity.class);
    }

    final List<String> baseSqlSegments = new ArrayList<>();
    final List<String> documentSqlSegments = new ArrayList<>();
    final List<String> documentSelectColumns = new ArrayList<>();
    final List<String> documentSetClauses = new ArrayList<>();
    KnowledgeBaseEntity baseLookupResult;
    KnowledgeDocumentEntity documentLookupResult;
    long baseCountResult;

    KnowledgeBaseMapper knowledgeBaseMapper() {
        return (KnowledgeBaseMapper) Proxy.newProxyInstance(
                KnowledgeBaseMapper.class.getClassLoader(),
                new Class<?>[]{KnowledgeBaseMapper.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "insert" -> 1;
                    case "selectList" -> {
                        recordSegment(baseSqlSegments, (AbstractWrapper<?, ?, ?>) args[0]);
                        yield baseLookupResult == null ? List.of() : List.of(baseLookupResult);
                    }
                    case "selectOne" -> {
                        recordSegment(baseSqlSegments, (AbstractWrapper<?, ?, ?>) args[0]);
                        yield baseLookupResult;
                    }
                    case "selectCount" -> {
                        recordSegment(baseSqlSegments, (AbstractWrapper<?, ?, ?>) args[0]);
                        yield baseCountResult;
                    }
                    case "update" -> {
                        recordSegment(baseSqlSegments, (AbstractWrapper<?, ?, ?>) args[1]);
                        yield 1;
                    }
                    case "delete" -> {
                        recordSegment(baseSqlSegments, (AbstractWrapper<?, ?, ?>) args[0]);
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
                    case "insert" -> 1;
                    case "selectList" -> {
                        AbstractWrapper<?, ?, ?> wrapper = (AbstractWrapper<?, ?, ?>) args[0];
                        recordSegment(documentSqlSegments, wrapper);
                        if (wrapper.getSqlSelect() != null) {
                            documentSelectColumns.add(wrapper.getSqlSelect());
                        }
                        yield documentLookupResult == null ? List.of() : List.of(documentLookupResult);
                    }
                    case "selectOne" -> {
                        recordSegment(documentSqlSegments, (AbstractWrapper<?, ?, ?>) args[0]);
                        yield documentLookupResult;
                    }
                    case "update" -> {
                        AbstractWrapper<?, ?, ?> wrapper = (AbstractWrapper<?, ?, ?>) args[1];
                        recordSegment(documentSqlSegments, wrapper);
                        if (wrapper.getSqlSet() != null) {
                            documentSetClauses.add(wrapper.getSqlSet());
                        }
                        yield 1;
                    }
                    case "countByKnowledgeBaseIds" -> {
                        Collection<UUID> kbIds = (Collection<UUID>) args[1];
                        yield kbIds.stream().map(kbId -> {
                            KnowledgeBaseDocumentCountRow row = new KnowledgeBaseDocumentCountRow();
                            row.setKnowledgeBaseId(kbId);
                            row.setDocCount(2L);
                            return row;
                        }).toList();
                    }
                    default -> throw new UnsupportedOperationException("Unsupported method: " + method.getName());
                });
    }

    private static void recordSegment(List<String> target, AbstractWrapper<?, ?, ?> wrapper) {
        if (wrapper != null) {
            target.add(wrapper.getSqlSegment());
        }
    }
}
