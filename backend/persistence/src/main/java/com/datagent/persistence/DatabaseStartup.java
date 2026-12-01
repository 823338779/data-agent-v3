package com.datagent.persistence;

import javax.sql.DataSource;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.sql.SQLException;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.core.io.ClassPathResource;
import org.springframework.stereotype.Component;

/** 在内嵌服务器接收请求前初始化 PostgreSQL，保留独立 H2 探针测试。 */
@Component
@RequiredArgsConstructor
class DatabaseStartup implements SmartInitializingSingleton {
    private static final String PRODUCT = "PostgreSQL";
    private static final String SCRIPT = "schema-postgresql.sql";
    private static final String SCHEMA_LOCK = "SELECT pg_advisory_xact_lock(761049812)";
    private static final String HISTORY_EXISTS = "SELECT to_regclass('agent_schema_history') IS NOT NULL";
    private static final String APPLIED = "SELECT 1 FROM agent_schema_history WHERE checksum=?";
    private static final String RECORD = "INSERT INTO agent_schema_history(checksum) VALUES (?)";
    private static final String SESSION_TABLE = "SELECT to_regclass('spring_session') IS NULL";
    private static final String SESSION_SCHEMA = "org/springframework/session/jdbc/schema-postgresql.sql";
    /** 根据部署模式初始化共享登录会话。 */
    private final RunLeaseService leases;
    /** 业务连接池及其数据库元数据。 */
    private final DataSource source;
    /** 事务化的运行恢复入口。 */
    private final SessionStore sessions;

    @Override
    public void afterSingletonsInstantiated() {
        try (Connection connection = source.getConnection()) {
            if (!PRODUCT.equals(connection.getMetaData().getDatabaseProductName())) {
                return;
            }
            // 整份脚本交给 PostgreSQL 原子执行，保留函数体和迁移块内的分号。
            String schema = new ClassPathResource(SCRIPT).getContentAsString(StandardCharsets.UTF_8);
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement()) {
                statement.execute(SCHEMA_LOCK);
                // 同版本启动只读迁移记录，避免与其他副本的会话或运行事务形成表锁反序。
                String checksum = org.springframework.util.DigestUtils.md5DigestAsHex(schema.getBytes(StandardCharsets.UTF_8));
                if (!applied(connection, statement, checksum)) {
                    statement.execute(schema);
                    try (var record = connection.prepareStatement(RECORD)) {
                        record.setString(1, checksum);
                        record.executeUpdate();
                    }
                }
                if (leases.enabled()) {
                    boolean missing;
                    try (java.sql.ResultSet rows = statement.executeQuery(SESSION_TABLE)) {
                        rows.next();
                        missing = rows.getBoolean(1);
                    }
                    if (missing) statement.execute(new ClassPathResource(SESSION_SCHEMA).getContentAsString(StandardCharsets.UTF_8));
                }
                connection.commit();
            } catch (SQLException error) {
                connection.rollback();
                throw error;
            }
        } catch (SQLException | IOException error) {
            throw new IllegalStateException("无法初始化 PostgreSQL 业务表", error);
        }
        // 幂等建表后，在独立事务中释放旧进程留下的活动运行。
        sessions.recover();
    }

    private static boolean applied(Connection connection, Statement statement, String checksum) throws SQLException {
        try (var exists = statement.executeQuery(HISTORY_EXISTS)) {
            exists.next();
            if (!exists.getBoolean(1)) return false;
        }
        try (var lookup = connection.prepareStatement(APPLIED)) {
            lookup.setString(1, checksum);
            try (var rows = lookup.executeQuery()) { return rows.next(); }
        }
    }
}
