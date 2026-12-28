package com.dataagent.tool.ods;

import com.dataagent.model.ods.OdsConnection;
import com.mysql.cj.jdbc.MysqlDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Locale;
import java.util.Set;
import org.springframework.stereotype.Component;

@Component
public class StarRocksConnections {
    private static final Set<String> SYSTEM_DATABASES = Set.of("information_schema", "sys", "mysql",
            "performance_schema", "statistics", "_statistics_", "_statistics", "starrocks_monitor", "__internal_schema");

    public void validate(String host, int port, String schema) {
        if (schema == null || !schema.matches("[a-zA-Z0-9_][a-zA-Z0-9_-]{0,63}")
                || SYSTEM_DATABASES.contains(schema.toLowerCase(Locale.ROOT))) {
            throw new OdsException("ODS_INVALID_SCHEMA", "请填写单个业务 schema 名称");
        }
        if (host == null || !host.matches("[a-zA-Z0-9-]+(\\.[a-zA-Z0-9-]+)*") || port < 1 || port > 65535) {
            throw new OdsException("ODS_INVALID_ENDPOINT", "请填写单个主机和有效端口");
        }
    }

    public Connection open(OdsConnection settings) {
        validate(settings.host(), settings.port(), settings.schema());
        MysqlDataSource source = new MysqlDataSource();
        source.setServerName(settings.host());
        source.setPort(settings.port());
        source.setDatabaseName(settings.schema());
        try {
            source.setSslMode("DISABLED");
            source.setConnectTimeout(5000);
            source.setSocketTimeout(15000);
            source.setAllowMultiQueries(false);
            source.setAllowLoadLocalInfile(false);
            return source.getConnection(settings.username(), settings.password());
        } catch (SQLException error) {
            OdsException failure = OdsException.database(error);
            if ("ODS_QUERY_FAILED".equals(failure.code())) {
                throw new OdsException("ODS_CONNECT_FAILED", "无法连接到上游数据源，请检查主机、端口和网络");
            }
            throw failure;
        }
    }
}
