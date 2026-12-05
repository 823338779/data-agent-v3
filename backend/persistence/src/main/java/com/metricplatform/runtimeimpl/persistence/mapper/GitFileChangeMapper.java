package com.metricplatform.runtimeimpl.persistence.mapper;

import java.util.List;
import java.util.UUID;
import com.metricplatform.runtimeimpl.persistence.entity.GitFileChangeEntity;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface GitFileChangeMapper {
    @Select("""
            SELECT user_id, session_id, file_sequence, path, original_blob_sha, original_content, current_content
            FROM git_file_change WHERE user_id = #{userId} AND session_id = #{sessionId} ORDER BY file_sequence
            """)
    List<GitFileChangeEntity> find(@Param("userId") UUID userId, @Param("sessionId") String sessionId);

    @Delete("DELETE FROM git_file_change WHERE user_id = #{userId} AND session_id = #{sessionId}")
    void delete(@Param("userId") UUID userId, @Param("sessionId") String sessionId);

    @Insert("""
            <script>
            INSERT INTO git_file_change (user_id, session_id, file_sequence, path, original_blob_sha, original_content, current_content)
            VALUES
            <foreach collection="files" item="file" separator=",">
                (#{file.userId}, #{file.sessionId}, #{file.fileSequence}, #{file.path}, #{file.originalBlobSha}, #{file.originalContent}, #{file.currentContent})
            </foreach>
            </script>
            """)
    void insert(@Param("files") List<GitFileChangeEntity> files);
}
