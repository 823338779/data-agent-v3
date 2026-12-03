package dev.reactchat.persistence;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Select;

import java.util.UUID;

/** 按会话保存和读取可下载的 Office 文件。 */
@Mapper
public interface ArtifactMapper {
    record File(String filename, byte[] content) { }

    @Insert("INSERT INTO chat_artifact (id, session_id, filename, content) VALUES (#{id}, #{sessionId}, #{filename}, #{content})")
    void insert(UUID id, UUID sessionId, String filename, byte[] content);

    @Select("SELECT filename, content FROM chat_artifact WHERE id = #{id} AND session_id = #{sessionId}")
    File find(UUID sessionId, UUID id);
}
