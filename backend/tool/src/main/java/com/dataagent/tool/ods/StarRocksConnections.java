package com.dataagent.tool.ods;

import com.dataagent.model.ods.OdsConnection;
import com.mysql.cj.jdbc.JdbcConnection;
import com.mysql.cj.jdbc.MysqlDataSource;
import com.mysql.cj.protocol.ServerSession;
import com.mysql.cj.protocol.a.NativeServerSession;
import java.sql.Connection;
import java.sql.SQLException;
import org.springframework.stereotype.Component;

@Component
public class StarRocksConnections {
    public void validate(String host, int port, String schema) {
        if (schema == null || !schema.matches("[a-zA-Z0-9_][a-zA-Z0-9_-]{0,63}")) {
            throw new OdsException("ODS_INVALID_SCHEMA", "请填写默认数据库名称");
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
            source.setAllowMultiQueries(true);
            source.setAllowLoadLocalInfile(false);
            JdbcConnection connection = source.getConnection(settings.username(), settings.password()).unwrap(JdbcConnection.class);
            // StarRocks 3.5 会返回多组结果，但握手未声明 CLIENT_MULTI_RESULTS，Connector/J 需要该标记才能读下一组。
            ServerSession session = connection.getSession().getServerSession();
            session.setClientParam(session.getClientParam() | NativeServerSession.CLIENT_MULTI_RESULTS);
            return connection;
        } catch (SQLException error) {
            OdsException failure = OdsException.database(error);
            if ("ODS_QUERY_FAILED".equals(failure.code())) {
                throw new OdsException("ODS_CONNECT_FAILED", "无法连接到上游数据源，请检查主机、端口和网络");
            }
            throw failure;
        }
    }
}
