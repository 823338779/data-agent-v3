package com.metricplatform.runtimeimpl.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.metricplatform.runtimeimpl.persistence.entity.MemoryItemEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface MemoryItemMapper extends BaseMapper<MemoryItemEntity> {
    /** 同一个键并发写入时，由数据库原子替换完整的值，保留首次创建时间。 */
    @Insert("""
            INSERT INTO agent_memory (user_id, id, id_hash, namespace, key_name, value_json, created_at, updated_at)
            VALUES (#{userId}, #{id}, #{idHash}, #{namespace,typeHandler=com.baomidou.mybatisplus.extension.handlers.JacksonTypeHandler},
                    #{keyName}, COALESCE(#{value,typeHandler=com.baomidou.mybatisplus.extension.handlers.JacksonTypeHandler}, 'null'),
                    CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
            ON CONFLICT (user_id, id_hash) DO UPDATE SET value_json = EXCLUDED.value_json, updated_at = EXCLUDED.updated_at
            """)
    void upsert(MemoryItemEntity item);
}
