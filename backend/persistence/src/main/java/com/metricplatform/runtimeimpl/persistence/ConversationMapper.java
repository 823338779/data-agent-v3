package com.metricplatform.runtimeimpl.persistence;

import java.time.Instant;
import java.util.List;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** MyBatis-Plus 插入消息；显式 SQL 管理锁、运行状态和有序读取。 */
@Mapper
interface ConversationMapper extends BaseMapper<ConversationMapper.MessageRow> {
    record SessionRow(String threadId, String title, Instant updatedAt) {}
    record RunRow(String runId, String status, String note) {}

    @TableName("chat_message")
    class MessageRow {
        @TableId(type = IdType.INPUT)
        public String id;
        public String runId;
        public int messageSeq;
        public String role;
        public String content;
        public int iteration;
        public String callsJson;
        public Integer assistantSeq;
        public String callId;
        public String toolName;
        public Boolean success;
        public Long durationMs;
        public boolean partial;
    }

    @Insert("INSERT INTO chat_session(thread_id,title) VALUES(#{thread},#{title}) ON CONFLICT DO NOTHING")
    void create(@Param("thread") String thread, @Param("title") String title);

    @Select("SELECT thread_id FROM chat_session WHERE thread_id=#{thread} FOR UPDATE")
    String lockSession(@Param("thread") String thread);

    @Select("SELECT EXISTS(SELECT 1 FROM chat_run WHERE thread_id=#{thread} AND status='RUNNING')")
    boolean active(@Param("thread") String thread);

    @Insert("INSERT INTO chat_run(run_id,thread_id,status) VALUES(#{run},#{thread},'RUNNING')")
    void start(@Param("run") String run, @Param("thread") String thread);

    @Select("SELECT thread_id FROM chat_run WHERE run_id=#{run} AND status='RUNNING' FOR UPDATE")
    String lockRun(@Param("run") String run);

    @Update("""
            UPDATE chat_run SET status=#{status},note=#{note},finished_at=CURRENT_TIMESTAMP
            WHERE run_id=#{run} AND status='RUNNING'
            """)
    int finish(@Param("run") String run, @Param("status") String status, @Param("note") String note);

    @Update("UPDATE chat_session SET updated_at=CURRENT_TIMESTAMP WHERE thread_id=#{thread}")
    void touch(@Param("thread") String thread);

    @Select("SELECT thread_id,title,updated_at FROM chat_session ORDER BY updated_at DESC,thread_id LIMIT 50")
    List<SessionRow> recent();

    @Select("SELECT thread_id,title,updated_at FROM chat_session WHERE thread_id=#{thread}")
    SessionRow session(@Param("thread") String thread);

    @Select("SELECT run_id,status,note FROM chat_run WHERE thread_id=#{thread} ORDER BY run_no")
    List<RunRow> runs(@Param("thread") String thread);

    @Select("""
            SELECT m.* FROM chat_message m JOIN chat_run r ON r.run_id=m.run_id
            WHERE r.thread_id=#{thread} ORDER BY r.run_no,m.message_seq
            """)
    List<MessageRow> messages(@Param("thread") String thread);

    @Delete("DELETE FROM chat_session WHERE thread_id=#{thread}")
    void clear(@Param("thread") String thread);

    @Update("""
            UPDATE chat_run SET status='INTERRUPTED',note=#{note},finished_at=CURRENT_TIMESTAMP WHERE status='RUNNING'
            """)
    void interruptActive(@Param("note") String note);
}
