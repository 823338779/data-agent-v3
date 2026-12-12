package com.dataagent.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.dataagent.persistence.entity.KnowledgeBaseEntity;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface KnowledgeBaseMapper extends BaseMapper<KnowledgeBaseEntity> {

    @Select("SELECT * FROM knowledge_bases WHERE user_id = #{userId} AND is_deleted = false ORDER BY updated_at DESC")
    List<KnowledgeBaseEntity> listByUser(@Param("userId") UUID userId);

    @Select("SELECT * FROM knowledge_bases WHERE id = #{id} AND user_id = #{userId} AND is_deleted = false")
    KnowledgeBaseEntity findByIdAndUser(@Param("id") UUID id, @Param("userId") UUID userId);

    @Select("SELECT id FROM knowledge_bases WHERE user_id = #{userId} AND is_deleted = false ORDER BY updated_at DESC")
    List<UUID> listActiveIdsByUser(@Param("userId") UUID userId);

    @Select("SELECT COUNT(1) FROM knowledge_bases WHERE user_id = #{userId} AND lower(name) = lower(#{name}) "
            + "AND is_deleted = false AND (#{excludeId}::uuid IS NULL OR id <> #{excludeId}::uuid)")
    long countByName(@Param("userId") UUID userId, @Param("name") String name, @Param("excludeId") UUID excludeId);

    @Update("UPDATE knowledge_bases SET name = #{name}, description = #{description} "
            + "WHERE id = #{id} AND user_id = #{userId} AND is_deleted = false")
    int updateOwned(@Param("id") UUID id, @Param("userId") UUID userId,
            @Param("name") String name, @Param("description") String description);

    @Update("UPDATE knowledge_bases SET is_deleted = true, deleted_at = CURRENT_TIMESTAMP "
            + "WHERE id = #{id} AND user_id = #{userId} AND is_deleted = false")
    int softDeleteOwned(@Param("id") UUID id, @Param("userId") UUID userId);
}
