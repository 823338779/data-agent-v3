package com.dataagent.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.dataagent.persistence.entity.UserMemoryEntity;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface UserMemoryMapper extends BaseMapper<UserMemoryEntity> {
    @Select("""
            SELECT DISTINCT tag FROM user_memory, jsonb_array_elements_text(tags) AS t(tag)
            WHERE user_id = #{userId} AND NOT is_deleted ORDER BY tag
            """)
    List<String> listTags(@Param("userId") UUID userId);

    @Select("""
            <script>
            SELECT id, content, tags::text AS tags_json FROM user_memory
            WHERE user_id = #{userId} AND NOT is_deleted
              AND EXISTS (SELECT 1 FROM jsonb_array_elements_text(tags) AS t(tag) WHERE tag IN
                <foreach collection="tags" item="tag" open="(" separator="," close=")">#{tag}</foreach>)
            ORDER BY updated_at DESC, id
            </script>
            """)
    List<UserMemoryEntity> search(@Param("userId") UUID userId, @Param("tags") List<String> tags);
}
