package com.dataagent.persistence.service;

import java.util.UUID;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.dataagent.persistence.entity.MemoryItemEntity;
import com.dataagent.model.memory.MemoryStore;
import com.dataagent.persistence.mapper.MemoryItemMapper;
import org.springframework.stereotype.Service;
import org.springframework.util.Assert;

/** 按命名空间和键读取或替换跨会话记忆。 */
@Service
public class PostgresMemoryStore extends ServiceImpl<MemoryItemMapper, MemoryItemEntity> implements MemoryStore {
    private static final ObjectMapper JSON_MAPPER = new ObjectMapper();

    public Optional<MemoryItemEntity> find(UUID userId, List<String> namespace, String key) {
        MemoryItemEntity item = memoryKey(namespace, key);
        return lambdaQuery().eq(MemoryItemEntity::getUserId, userId).eq(MemoryItemEntity::getMemoryKeyHash, item.getMemoryKeyHash()).oneOpt();
    }

    @Override
    public Optional<Map<String, Object>> findValue(UUID userId, List<String> namespace, String key) {
        return find(userId, namespace, key).map(MemoryItemEntity::getValue);
    }

    @Override
    public void put(UUID userId, List<String> namespace, String key, Map<String, Object> value) {
        MemoryItemEntity item = memoryKey(namespace, key);
        item.setUserId(userId);
        item.setValue(value);
        getBaseMapper().upsert(item);
    }

    private MemoryItemEntity memoryKey(List<String> namespace, String key) {
        Assert.notNull(namespace, "namespace 不能为空");
        Assert.isTrue(key != null && !key.trim().isEmpty(), "key 不能为空");
        // 保持旧表的标识格式：按 namespace、key 顺序编码 JSON，对 Base64 编码后的字节取 SHA-256。
        try {
            byte[] encodedMemoryKeyBytes = Base64.getEncoder().encode(JSON_MAPPER.writeValueAsBytes(new MemoryKey(namespace, key)));
            MemoryItemEntity item = new MemoryItemEntity();
            item.setNamespace(namespace);
            item.setMemoryKey(key);
            item.setEncodedMemoryKey(new String(encodedMemoryKeyBytes, StandardCharsets.US_ASCII));
            item.setMemoryKeyHash(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(encodedMemoryKeyBytes)));
            return item;
        } catch (JsonProcessingException failure) {
            throw new IllegalArgumentException("记忆键无法编码", failure);
        } catch (NoSuchAlgorithmException failure) {
            throw new IllegalStateException(failure);
        }
    }

    @JsonPropertyOrder({"namespace", "key"})
    private record MemoryKey(List<String> namespace, String key) {}
}
