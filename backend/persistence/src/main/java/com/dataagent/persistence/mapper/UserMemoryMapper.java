package com.dataagent.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.dataagent.persistence.entity.UserMemoryEntity;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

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

    @Select("""
            SELECT id, content, tags::text AS tags_json, version FROM user_memory
            WHERE user_id = #{userId} AND id = #{id} AND NOT is_deleted
            """)
    UserMemoryEntity findOwned(@Param("userId") UUID userId, @Param("id") UUID id);

    @Update("""
            UPDATE user_memory SET content = #{content}, tags = CAST(#{tagsJson} AS jsonb), version = version + 1
            WHERE user_id = #{userId} AND id = #{id} AND NOT is_deleted AND version = #{version}
            """)
    int replaceOwned(UserMemoryEntity row);

    @Update("""
            UPDATE user_memory SET is_deleted = true, version = version + 1
            WHERE user_id = #{userId} AND id = #{id} AND NOT is_deleted AND version = #{version}
            """)
    int softDeleteOwned(@Param("userId") UUID userId, @Param("id") UUID id, @Param("version") long version);
}
