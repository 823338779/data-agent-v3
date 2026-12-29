package com.dataagent.tool.ods;

import com.dataagent.model.ods.OdsQueryResult;
import com.dataagent.model.ods.OdsResultColumn;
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
public class OdsQueryRunner {
    private static final long MAX_SAFE_INTEGER = 9007199254740991L;

    public Object execute(Connection db, String sql) {
        try (Statement statement = db.createStatement()) {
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
            throw OdsException.database(error, sql);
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
            throw new OdsException("ODS_CANCELLED", "上游数据源 SQL 执行已取消");
        }
    }
}
