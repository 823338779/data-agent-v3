package com.dataagent.app.persistence;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/** 仅用于集成测试中的 DDL、PostgreSQL 系统目录查询与 Flyway 历史版本旧表验证。 */
@Mapper
public interface TestSqlMapper {
    @Update("${sql}")
    int execute(@Param("sql") String sql);

    @Select("${sql}")
    String selectString(@Param("sql") String sql);

    @Select("${sql}")
    Integer selectInteger(@Param("sql") String sql);

    @Select("${sql}")
    Boolean selectBoolean(@Param("sql") String sql);

    @Select("${sql}")
    List<String> selectStrings(@Param("sql") String sql);

    @Select("${sql}")
    List<UUID> selectUuids(@Param("sql") String sql);

    @Select("${sql}")
    Map<String, Object> selectMap(@Param("sql") String sql);

    @Select("${sql}")
    List<Map<String, Object>> selectMaps(@Param("sql") String sql);

    @Select("SELECT EXISTS (SELECT 1 FROM pg_stat_activity WHERE cardinality(pg_blocking_pids(pid)) > 0 AND query LIKE '%FROM user_account%FOR UPDATE%')")
    boolean hasBlockedAccountLock();

    @Select("SELECT version()")
    String selectPostgresVersion();

    @Select("SELECT to_regclass(#{relation}) IS NULL")
    boolean isRelationMissing(@Param("relation") String relation);

    @Select("SELECT column_name FROM information_schema.columns WHERE table_schema = 'public' AND table_name = #{tableName}")
    List<String> selectTableColumns(@Param("tableName") String tableName);

    @Select("SELECT column_name FROM information_schema.columns WHERE table_schema = 'public' AND table_name = #{tableName} AND data_type = 'jsonb' AND is_nullable = 'NO'")
    List<String> selectNonNullJsonbColumns(@Param("tableName") String tableName);

    @Insert("INSERT INTO chat_session(user_id,session_id,title) VALUES (#{userId}, #{sessionId}, #{title})")
    int insertLegacySession(@Param("userId") UUID userId, @Param("sessionId") String sessionId, @Param("title") String title);

    @Insert("INSERT INTO chat_run(user_id,run_id,session_id,status) VALUES (#{userId}, #{runId}, #{sessionId}, #{status})")
    int insertLegacyRun(@Param("userId") UUID userId, @Param("runId") String runId, @Param("sessionId") String sessionId,
                        @Param("status") String status);

    @Insert("""
            INSERT INTO chat_checkpoint(user_id,session_id,run_id,model_messages,workflow_state,business_data)
            SELECT #{userId}, 'saved', id, messages, state, '{"report":"月报"}' FROM (VALUES
                ('ordinary', CAST(#{batch} AS jsonb), jsonb_build_object('chatPending', CAST(#{question} AS jsonb) || '{"workflowInvitation":false}'::jsonb)),
                ('early', '[]'::jsonb, jsonb_build_object('nextNode', '__chat_ask_user__', 'pendingQuestion', CAST(#{question} AS jsonb),
                    'child', jsonb_build_object('messages', CAST(#{batch} AS jsonb), 'interruption', '{"toolName":"ask_user"}'::jsonb))),
                ('invite', CAST(#{batch} AS jsonb), jsonb_build_object('chatPending', CAST(#{question} AS jsonb) || '{"workflowInvitation":true}'::jsonb)),
                ('closed', '[]'::jsonb, '{"nextNode":"analyze","pendingQuestion":{"toolCallId":"Q"}}'::jsonb)
            ) checkpoints(id, messages, state)
            """)
    int insertVersion20Checkpoints(@Param("userId") UUID userId, @Param("batch") String batch,
                                   @Param("question") String question);

    @Select("""
            SELECT run_id FROM chat_checkpoint
            WHERE pending_question = CAST(#{question} AS jsonb) AND model_messages = CAST(#{batch} AS jsonb)
            """)
    List<String> selectRunsWithMatchingCheckpoint(@Param("question") String question, @Param("batch") String batch);

    @Insert("""
            INSERT INTO chat_checkpoint(user_id,session_id,run_id,state_data)
            VALUES (#{userId}, 'saved', 'saved-run',
                '{"version":2,"system":{"messages":[],"workflow":{}},"businessData":{"report":"月报"}}')
            """)
    int insertVersion16Checkpoint(@Param("userId") UUID userId);

    @Insert("INSERT INTO ai_session(user_id,id,created_at,metadata,event_version) VALUES (#{userId}, #{sessionId}, CURRENT_TIMESTAMP, '{}', 2)")
    int insertVersion15AiSession(@Param("userId") UUID userId, @Param("sessionId") String sessionId);

    @Insert("INSERT INTO ai_session(user_id,id,created_at,metadata) VALUES (#{userId}, #{sessionId}, CURRENT_TIMESTAMP, '{}')")
    int insertVersion13AiSession(@Param("userId") UUID userId, @Param("sessionId") String sessionId);

    @Insert("INSERT INTO ai_session_index(user_id,session_id,attr_name,attr_value) VALUES (#{userId}, #{sessionId}, 'principal', 'admin')")
    int insertVersion13AiSessionIndex(@Param("userId") UUID userId, @Param("sessionId") String sessionId);

    @Insert("""
            INSERT INTO ai_session_event
                (user_id,id,session_id,"timestamp",message_type,message_content,payload,metadata)
            VALUES
                (#{userId}, 'q', 'legacy', CURRENT_TIMESTAMP, 'USER', '旧问题',
                    '{"parts":[{"type":"text","text":"旧问题","attributes":{}}],"metadata":{"messageType":"USER"},"payload":{}}',
                    '{"runId":"legacy-run"}'),
                (#{userId}, 'a', 'legacy', CURRENT_TIMESTAMP, 'ASSISTANT', '旧回答',
                    '{"parts":[{"type":"text","text":"旧回答","attributes":{}}],"metadata":{"messageType":"ASSISTANT","messageSequence":1,"modelIteration":1},"payload":{}}',
                    '{"runId":"legacy-run"}')
            """)
    int insertVersion15Events(@Param("userId") UUID userId);

    @Insert("INSERT INTO git_change_set (session_id, state_data) VALUES (#{sessionId}, CAST(#{stateJson} AS jsonb))")
    int insertVersion11Draft(@Param("sessionId") String sessionId, @Param("stateJson") String stateJson);

    @Delete("DELETE FROM git_change_set WHERE session_id = #{sessionId}")
    int deleteChangeSetBySession(@Param("sessionId") String sessionId);
}
