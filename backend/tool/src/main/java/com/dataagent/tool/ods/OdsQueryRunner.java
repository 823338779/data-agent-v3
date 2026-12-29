package com.dataagent.tool.ods;

import com.dataagent.model.ods.*;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.sql.*;
import java.util.ArrayList;
import java.util.List;
import org.springframework.stereotype.Component;

@Component
public class OdsQueryRunner {
    private static final long MAX_SAFE_INTEGER = 9007199254740991L;

    public OdsQueryResult read(Connection db, OdsPreparedSql query, int limit) {
        try (Statement settings = db.createStatement(); PreparedStatement statement = db.prepareStatement(query.sql())) {
            checkCancelled(statement);
            settings.execute("SET query_timeout=15");
            statement.setQueryTimeout(15);
            statement.setFetchSize(Integer.MIN_VALUE);
            for (int i = 0; i < query.parameters().size(); i++) {
                statement.setObject(i + 1, query.parameters().get(i));
            }
            try (ResultSet result = statement.executeQuery()) {
                return readRows(statement, result, limit);
            }
        } catch (SQLException error) {
            throw OdsException.database(error, query);
        }
    }

    private OdsQueryResult readRows(PreparedStatement statement, ResultSet result, int limit) throws SQLException {
        ResultSetMetaData meta = result.getMetaData();
        List<OdsResultColumn> columns = new ArrayList<>();
        for (int column = 1; column <= meta.getColumnCount(); column++) {
            columns.add(new OdsResultColumn(meta.getColumnLabel(column), meta.getColumnTypeName(column)));
        }
        List<List<Object>> rows = new ArrayList<>();
        int bytes = 0;
        while (result.next()) {
            checkCancelled(statement);
            if (rows.size() == limit) return new OdsQueryResult(columns, rows, limit, true, "ROW_LIMIT");
            List<Object> row = new ArrayList<>();
            for (int column = 1; column <= columns.size(); column++) row.add(value(result.getObject(column)));
            bytes += OdsReceiptWriter.rowSize(row);
            if (bytes > OdsReceiptWriter.MAX_BYTES) {
                if (rows.isEmpty()) throw OdsReceiptWriter.tooLarge();
                return new OdsQueryResult(columns, rows, rows.size(), true, "BYTE_LIMIT");
            }
            rows.add(row);
        }
        return new OdsQueryResult(columns, rows, rows.size(), false, null);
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

    private void checkCancelled(PreparedStatement statement) throws SQLException {
        if (Thread.currentThread().isInterrupted()) {
            statement.cancel();
            throw new OdsException("ODS_CANCELLED", "上游数据源查询已取消");
        }
    }
}
