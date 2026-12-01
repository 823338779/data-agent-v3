package com.datagent.persistence;

import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** PostgreSQL 服务器时钟决定集群运行的所有权。 */
@Service
public class RunLeaseService {
    private static final String CLAIM = "UPDATE agent_run SET lease_owner=?,lease_until=clock_timestamp()+interval '60 seconds' WHERE id=?";
    private static final String RENEW = "UPDATE agent_run SET lease_until=clock_timestamp()+interval '60 seconds' WHERE lease_owner=? AND status='RUNNING' AND lease_until>clock_timestamp()";
    private static final String EXPIRE = """
            WITH expired AS (
                UPDATE agent_run SET status='FAILED', failure='运行实例已离线',ended_at=clock_timestamp()
                WHERE status='RUNNING' AND (lease_until IS NULL OR lease_until<=clock_timestamp()) RETURNING id
            ) UPDATE agent_session SET active_run_id=NULL WHERE active_run_id IN (SELECT id FROM expired)
            """;
    private static final String ACTIVE = "SELECT count(*) FROM agent_run WHERE id=? AND lease_owner=? AND status='RUNNING' AND lease_until>clock_timestamp()";
    /** 只续租本次 JVM 启动领取的运行。 */
    private final UUID owner = UUID.randomUUID();
    /** 读写租约使用当前业务事务连接。 */
    private final JdbcTemplate jdbc;
    /** 所有副本统一开启的部署模式。 */
    private final boolean enabled;

    public RunLeaseService(JdbcTemplate jdbc, @Value("${agent.cluster.enabled:false}") boolean enabled) {
        this.jdbc = jdbc;
        this.enabled = enabled;
    }

    public boolean enabled() { return enabled; }

    public void claim(String runId) {
        if (enabled) jdbc.update(CLAIM, owner, runId);
    }

    public boolean active(String runId) {
        return !enabled || Integer.valueOf(1).equals(jdbc.queryForObject(ACTIVE, Integer.class, runId, owner));
    }

    /** 周期独立于模型请求和浏览器连接。过期租约禁止复活。 */
    @Scheduled(fixedDelay = 10000, initialDelay = 10000)
    @Transactional
    public void maintain() {
        if (enabled) {
            jdbc.update(RENEW, owner);
            recoverExpired();
        }
    }

    public void recoverExpired() { jdbc.update(EXPIRE); }
}
