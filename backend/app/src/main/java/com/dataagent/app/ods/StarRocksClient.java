package com.dataagent.app.ods;

import com.dataagent.model.account.AccountException;
import com.dataagent.model.ods.OdsConnection;
import com.dataagent.model.ods.OdsQueryResult;
import com.dataagent.model.ods.OdsResultColumn;
import com.mysql.cj.jdbc.JdbcConnection;
import com.mysql.cj.jdbc.MysqlDataSource;
import com.mysql.cj.protocol.ServerSession;
import com.mysql.cj.protocol.a.NativeServerSession;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
class StarRocksClient {
    private static final long MAX_SAFE_INTEGER = 9007199254740991L;

    void validate(String host, int port, String schema) {
        if (schema == null || !schema.matches("[a-zA-Z0-9_][a-zA-Z0-9_-]{0,63}")) {
            throw new AccountException(400, "ODS_INVALID_SCHEMA", "请填写默认数据库名称");
        }
        if (host == null || !host.matches("[a-zA-Z0-9-]+(\\.[a-zA-Z0-9-]+)*") || port < 1 || port > 65535) {
            throw new AccountException(400, "ODS_INVALID_ENDPOINT", "请填写单个主机和有效端口");
        }
    }

    Connection open(OdsConnection settings) {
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
            throw StarRocksSqlError.from(error, null);
        }
    }

    Object query(OdsConnection settings, String sql) {
        try (Connection db = open(settings); Statement statement = db.createStatement()) {
            checkCancelled(statement);
            statement.setEscapeProcessing(false);
            List<Object> results = new ArrayList<>();
            boolean hasRows = statement.execute(sql);
            while (hasRows || statement.getLargeUpdateCount() != -1) {
                if (hasRows) {
                    try (ResultSet rows = statement.getResultSet()) {
                        results.add(readRows(statement, rows));
                    }
                } else {
                    results.add(Map.of("affectedRows", statement.getLargeUpdateCount()));
                }
                hasRows = statement.getMoreResults();
            }
            return results.size() == 1 ? results.get(0) : results;
        } catch (SQLException error) {
            throw StarRocksSqlError.from(error, sql);
        }
    }

    private OdsQueryResult readRows(Statement statement, ResultSet result) throws SQLException {
        ResultSetMetaData meta = result.getMetaData();
        List<OdsResultColumn> columns = new ArrayList<>();
        for (int column = 1; column <= meta.getColumnCount(); column++) {
            columns.add(new OdsResultColumn(meta.getColumnLabel(column), meta.getColumnTypeName(column)));
        }
        List<List<Object>> rows = new ArrayList<>();
        while (result.next()) {
            checkCancelled(statement);
            List<Object> row = new ArrayList<>(columns.size());
            for (int column = 1; column <= columns.size(); column++) row.add(value(result.getObject(column)));
            rows.add(row);
        }
        return new OdsQueryResult(columns, rows, rows.size());
    }

    private Object value(Object cell) {
        if (cell instanceof BigDecimal decimal) return decimal.toPlainString();
        if (cell instanceof BigInteger integer && integer.abs().bitLength() > 53) return integer.toString();
        if (cell instanceof Long number && (number > MAX_SAFE_INTEGER || number < -MAX_SAFE_INTEGER)) {
            return number.toString();
        }
        if (cell instanceof java.util.Date) return cell.toString();
        return cell;
    }

    private void checkCancelled(Statement statement) throws SQLException {
        if (Thread.currentThread().isInterrupted()) {
            statement.cancel();
            throw new AccountException(400, "ODS_CANCELLED", "上游数据源 SQL 执行已取消");
        }
    }
}
