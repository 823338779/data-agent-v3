package com.dataagent.tool.ods;

import com.dataagent.model.ods.OdsConnection;
import com.dataagent.model.ods.OdsEndpoint;
import com.mysql.cj.jdbc.MysqlDataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public class StarRocksConnections {
    private static final Set<String> SYSTEM_DATABASES = Set.of("information_schema", "sys", "mysql",
            "performance_schema", "statistics", "_statistics_", "_statistics", "starrocks_monitor", "__internal_schema");
    private final List<OdsEndpoint> endpoints;

    public StarRocksConnections(List<OdsEndpoint> endpoints) {
        this.endpoints = List.copyOf(endpoints);
    }

    public void validate(String host, int port, String schema) {
        endpoint(host, port, schema);
    }

    private OdsEndpoint endpoint(String host, int port, String schema) {
        if (schema == null || !schema.matches("[a-zA-Z0-9_][a-zA-Z0-9_-]{0,63}")
                || SYSTEM_DATABASES.contains(schema.toLowerCase(Locale.ROOT))) {
            throw new OdsException("ODS_INVALID_SCHEMA", "请填写单个业务 schema 名称");
        }
        if (host == null || !host.matches("[a-zA-Z0-9-]+(\\.[a-zA-Z0-9-]+)*") || port < 1 || port > 65535) {
            throw new OdsException("ODS_INVALID_ENDPOINT", "请填写单个主机和有效端口");
        }
        return endpoints.stream().filter(item -> host.equalsIgnoreCase(item.host()) && port == item.port())
                .findFirst().orElseThrow(() -> new OdsException("ODS_ENDPOINT_DENIED", "该主机和端口未获服务端授权"));
    }

    public Connection open(OdsConnection settings) {
        OdsEndpoint target = endpoint(settings.host(), settings.port(), settings.schema());
        MysqlDataSource source = new MysqlDataSource();
        source.setServerName(target.host());
        source.setPort(target.port());
        source.setDatabaseName(settings.schema());
        try {
            source.setSslMode(target.allowPlaintext() ? "DISABLED" : "VERIFY_IDENTITY");
            source.setConnectTimeout(5000);
            source.setSocketTimeout(15000);
            source.setAllowMultiQueries(false);
            source.setAllowLoadLocalInfile(false);
            return source.getConnection(settings.username(), settings.password());
        } catch (SQLException error) {
            OdsException failure = OdsException.database(error);
            if ("ODS_QUERY_FAILED".equals(failure.code())) {
                throw new OdsException("ODS_CONNECT_FAILED", "无法连接到 ODS，请检查网络与证书");
            }
            throw failure;
        }
    }
}
