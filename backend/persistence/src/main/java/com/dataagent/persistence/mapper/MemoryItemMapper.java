package com.dataagent.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.dataagent.persistence.entity.MemoryItemEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;

@Mapper
public interface MemoryItemMapper extends BaseMapper<MemoryItemEntity> {
    /** 同一个键并发写入时，由数据库原子替换完整的值，保留首次创建时间。 */
    @Insert("""
            INSERT INTO agent_memory (user_id, id, id_hash, namespace, key_name, value_json, updated_at)
            VALUES (#{userId}, #{encodedMemoryKey}, #{memoryKeyHash}, #{namespace,typeHandler=com.baomidou.mybatisplus.extension.handlers.JacksonTypeHandler},
                    #{memoryKey}, COALESCE(#{value,typeHandler=com.baomidou.mybatisplus.extension.handlers.JacksonTypeHandler}, 'null'),
                    CURRENT_TIMESTAMP)
            ON CONFLICT (user_id, id_hash) DO UPDATE SET value_json = EXCLUDED.value_json, updated_at = EXCLUDED.updated_at, is_deleted=false
            """)
    void upsert(MemoryItemEntity item);
}
