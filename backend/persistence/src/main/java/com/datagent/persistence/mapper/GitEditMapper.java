package com.datagent.persistence.mapper;

import java.util.UUID;
import java.util.List;
import java.nio.charset.StandardCharsets;
import org.apache.ibatis.annotations.*;

/** 按原助手消息定位建模写入的准备、核对与回执。 */
@Mapper
public interface GitEditMapper {
    String COLUMNS = "SELECT session_id,run_id,assistant_seq,call_id,parent_sha,candidate_sha,stamp,paths,state FROM agent_git_edit WHERE NOT is_deleted AND ";
    String KEY = "run_id=#{runId} AND assistant_seq=#{assistantSeq} AND call_id=#{callId}";
    String PENDING = "PENDING", PUSHED = "PUSHED", UNCHANGED = "UNCHANGED", CONFLICT = "HEAD_CHANGED", NOT_SENT = "NOT_SENT";
    record Entry(String sessionId,String runId,int assistantSeq,String callId,String parentSha,String candidateSha,String stamp,String paths,String state) {
        public String operation() { return operation(runId,assistantSeq,callId); }
        public static String operation(String runId,int seq,String callId) {
            return UUID.nameUUIDFromBytes((runId+":"+seq+":"+callId).getBytes(StandardCharsets.UTF_8)).toString();
        }
    }
    @Select(COLUMNS + KEY) Entry existing(String runId,int assistantSeq,String callId);
    String CAN_COMPARE = "state='PENDING' AND NOT awaiting_comparison AND active_sends>0 "
            + "AND (send_until IS NULL OR send_until<=clock_timestamp()) "
            + "AND EXISTS (SELECT 1 FROM agent_run WHERE id=#{runId} AND status!='RUNNING') AND "+KEY;
    @Select("SELECT EXISTS(SELECT 1 FROM agent_git_edit WHERE "+CAN_COMPARE+")") boolean canCompare(Entry entry);
    @Update("UPDATE agent_git_edit SET awaiting_comparison=true WHERE "+CAN_COMPARE) int awaitComparison(Entry entry);
    @Select(COLUMNS+"session_id=#{sessionId} AND state='PENDING' AND awaiting_comparison") List<Entry> comparisons(String sessionId);
    // 同父的其他候选不可能再通过远端比较；已存在的兄弟提交即为最终证据。
    @Update("UPDATE agent_git_edit SET state='NOT_SENT' WHERE session_id=#{sessionId} AND state='PENDING' "
            + "AND awaiting_comparison AND parent_sha=#{parentSha} AND candidate_sha!=#{candidateSha}")
    void closeSiblings(Entry winner);
    @Select(COLUMNS+"session_id=#{sessionId} AND state='PENDING' AND NOT awaiting_comparison") Entry pending(String sessionId);
    @Select(COLUMNS+"session_id=#{sessionId} ORDER BY create_at,run_id,assistant_seq,call_id") List<Entry> history(String sessionId);
    // 网络发送前在原运行锁内登记，终态核对只能关闭尚无在途传输的操作。
    @Update("UPDATE agent_git_edit SET active_sends=active_sends+1,send_until=clock_timestamp()+interval '2 minutes' WHERE state='PENDING' AND NOT awaiting_comparison AND "+KEY)
    int startSend(Entry entry);
    @Update("UPDATE agent_git_edit SET active_sends=active_sends-1 WHERE active_sends>0 AND "+KEY)
    void endSend(Entry entry);
    @Update("UPDATE agent_git_edit SET send_until=clock_timestamp() WHERE state='PENDING' AND "+KEY)
    void transportEnded(Entry entry);
    @Insert("""
        INSERT INTO agent_git_edit(session_id,run_id,assistant_seq,call_id,parent_sha,candidate_sha,stamp,paths,state)
        VALUES(#{sessionId},#{runId},#{assistantSeq},#{callId},#{parentSha},#{candidateSha},#{stamp},#{paths},#{state})
        ON CONFLICT DO NOTHING
        """) int prepare(Entry entry);
    @Update("UPDATE agent_git_edit SET state=#{state} WHERE state='PENDING' AND (#{state}!='NOT_SENT' OR active_sends=0) AND "+KEY)
    int finish(String runId,int assistantSeq,String callId,String state);
    @Update("UPDATE agent_session SET last_confirmed_sha=#{sha} WHERE id=#{sessionId}") void confirm(String sessionId,String sha);
    @Select("""
        SELECT c->>'arguments' FROM agent_message m CROSS JOIN LATERAL jsonb_array_elements(m.payload->'calls') c
        WHERE m.run_id=#{runId} AND m.seq=#{assistantSeq} AND c->>'id'=#{callId}
        """) String arguments(Entry entry);
    // 仅更新同一助手批次、同一工具 ID 的临时回执，原消息序号不变。
    @Update("""
        UPDATE agent_message SET payload=CAST(#{payload} AS jsonb)
        WHERE run_id=#{runId} AND seq=(SELECT m.seq + c.ord FROM agent_message m,
            jsonb_array_elements(m.payload->'calls') WITH ORDINALITY c(item,ord)
            WHERE m.run_id=#{runId} AND m.seq=#{assistantSeq} AND c.item->>'id'=#{callId})
        AND payload->>'toolCallId'=#{callId} AND (payload->>'content')::jsonb->>'code'='PUSH_UNCONFIRMED'
        """) void resolveReceipt(String runId,int assistantSeq,String callId,String payload);
    @Select("SELECT status='RUNNING' FROM agent_run WHERE id=#{runId}") boolean running(String runId);
}
