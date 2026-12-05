package com.metricplatform.runtimeimpl.persistence.mapper;

import java.util.List;
import com.metricplatform.runtimeimpl.persistence.entity.GitFileChangeEntity;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface GitFileChangeMapper {
    @Select("""
            SELECT session_id, file_sequence, path, original_blob_sha, original_content, current_content
            FROM git_file_change WHERE session_id = #{sessionId} ORDER BY file_sequence
            """)
    List<GitFileChangeEntity> find(@Param("sessionId") String sessionId);

    @Delete("DELETE FROM git_file_change WHERE session_id = #{sessionId}")
    void delete(@Param("sessionId") String sessionId);

    @Insert("""
            <script>
            INSERT INTO git_file_change (session_id, file_sequence, path, original_blob_sha, original_content, current_content)
            VALUES
            <foreach collection="files" item="file" separator=",">
                (#{file.sessionId}, #{file.fileSequence}, #{file.path}, #{file.originalBlobSha}, #{file.originalContent}, #{file.currentContent})
            </foreach>
            </script>
            """)
    void insert(@Param("files") List<GitFileChangeEntity> files);
}
