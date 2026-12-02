package dev.reactchat.persistence;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** 单用户长期记忆由所有会话共享。版本条件防止并发写入相互覆盖。 */
@Mapper
public interface MemoryMapper {
    record Snapshot(String content, long revision) { }

    @Select("SELECT content, revision FROM chat_memory WHERE id = 1")
    Snapshot read();

    @Update("UPDATE chat_memory SET content = #{content}, revision = revision + 1 WHERE id = 1 AND revision = #{revision}")
    int update(@Param("revision") long revision, @Param("content") String content);
}
