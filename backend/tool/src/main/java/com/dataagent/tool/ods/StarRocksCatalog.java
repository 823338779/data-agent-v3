package com.dataagent.tool.ods;

import com.dataagent.model.ods.OdsColumn;
import com.dataagent.model.ods.OdsPage;
import com.dataagent.model.ods.OdsTable;
import com.dataagent.model.ods.OdsTableDetail;
import java.sql.*;
import java.util.ArrayList;
import java.util.List;

public class StarRocksCatalog {
    // StarRocks 3.5 的内置目录在 information_schema.tables 中标记为 def。
    private static final String DIRECTORY = """
             FROM information_schema.tables t
             JOIN information_schema.tables_config c
               ON c.table_schema=t.table_schema AND c.table_name=t.table_name
             LEFT JOIN information_schema.materialized_views m
               ON m.table_schema=t.table_schema AND m.table_name=t.table_name
             WHERE t.table_schema=? AND t.table_catalog='def' AND t.table_type='BASE TABLE'
               AND t.engine='StarRocks' AND c.table_engine='OLAP' AND m.table_name IS NULL
            """;
    private static final String DETAILS = """
            SELECT t.table_name,t.table_type,t.table_comment,c.table_model,c.primary_key,
                   c.partition_key,c.distribute_key
            """ + DIRECTORY + " AND t.table_name=?";
    private static final String COLUMNS = """
            SELECT column_name,ordinal_position,column_type,is_nullable,column_default,column_comment
            FROM information_schema.columns WHERE table_schema=? AND table_name=?
            ORDER BY ordinal_position LIMIT ? OFFSET ?
            """;
    private static final String KEY_COLUMNS = """
            SELECT column_name FROM information_schema.columns WHERE table_schema=? AND table_name=?
            AND column_key IN ('DUP','PRI','UNI','AGG') ORDER BY ordinal_position
            """;

    public long count(Connection db, String schema) {
        try (PreparedStatement query = db.prepareStatement("SELECT COUNT(*) " + DIRECTORY)) {
            query.setString(1, schema);
            try (ResultSet rows = query.executeQuery()) {
                rows.next();
                return rows.getLong(1);
            }
        } catch (SQLException error) {
            throw OdsException.database(error);
        }
    }

    public OdsPage<OdsTable> list(Connection db, String schema, String keyword, int offset, int limit) {
        String sql = "SELECT t.table_name,t.table_type,t.table_comment " + DIRECTORY
                + " AND LOCATE(?,t.table_name)>0 ORDER BY t.table_name LIMIT ? OFFSET ?";
        try (PreparedStatement query = db.prepareStatement(sql)) {
            query.setString(1, schema);
            query.setString(2, keyword == null ? "" : keyword);
            query.setInt(3, limit + 1);
            query.setInt(4, offset);
            try (ResultSet rows = query.executeQuery()) {
                List<OdsTable> tables = new ArrayList<>();
                while (rows.next()) tables.add(table(rows));
                return page(tables, offset, limit);
            }
        } catch (SQLException error) {
            throw OdsException.database(error);
        }
    }

    public String requireTable(Connection db, String schema, String table) {
        try (PreparedStatement query = db.prepareStatement(DETAILS)) {
            try (ResultSet rows = matching(query, schema, table)) {
                return rows.getString(1);
            }
        } catch (SQLException error) {
            throw OdsException.database(error);
        }
    }

    public OdsTableDetail describe(Connection db, String schema, String table, int offset, int limit, boolean includeDdl) {
        try (PreparedStatement query = db.prepareStatement(DETAILS);
                ResultSet rows = matching(query, schema, table)) {
            OdsTable match = table(rows);
            String keys = rows.getString(5);
            if (keys == null || keys.isEmpty()) keys = keyColumns(db, schema, match.name());
            OdsPage<OdsColumn> columns = columns(db, schema, match.name(), offset, limit);
            String ddl = includeDdl ? ddl(db, schema, match.name()) : null;
            String note = includeDdl && ddl == null ? "无法安全提取表定义，请参考字段信息" : null;
            return new OdsTableDetail(match, columns, rows.getString(4), keys, rows.getString(6), rows.getString(7),
                    ddl, note);
        } catch (SQLException error) {
            throw OdsException.database(error);
        }
    }

    private ResultSet matching(PreparedStatement query, String schema, String table) throws SQLException {
        if (table == null || table.isBlank() || table.contains(".")) throw unavailable();
        query.setString(1, schema);
        query.setString(2, table);
        ResultSet rows = query.executeQuery();
        if (!rows.next() || !table.equals(rows.getString(1))) throw unavailable();
        return rows;
    }

    private OdsException unavailable() {
        return new OdsException("ODS_TABLE_UNAVAILABLE", "请指定当前 schema 中可读取的单个原生表名");
    }

    private OdsTable table(ResultSet rows) throws SQLException {
        return new OdsTable(rows.getString(1), rows.getString(2), rows.getString(3));
    }

    private String keyColumns(Connection db, String schema, String table) throws SQLException {
        try (PreparedStatement query = db.prepareStatement(KEY_COLUMNS)) {
            query.setString(1, schema);
            query.setString(2, table);
            try (ResultSet rows = query.executeQuery()) {
                List<String> names = new ArrayList<>();
                while (rows.next()) names.add(rows.getString(1));
                return names.isEmpty() ? null : String.join(", ", names);
            }
        }
    }

    private OdsPage<OdsColumn> columns(Connection db, String schema, String table, int offset, int limit)
            throws SQLException {
        try (PreparedStatement query = db.prepareStatement(COLUMNS)) {
            query.setString(1, schema);
            query.setString(2, table);
            query.setInt(3, limit + 1);
            query.setInt(4, offset);
            try (ResultSet rows = query.executeQuery()) {
                List<OdsColumn> columns = new ArrayList<>();
                while (rows.next()) {
                    columns.add(new OdsColumn(rows.getString(1), rows.getInt(2), rows.getString(3),
                            "YES".equals(rows.getString(4)), rows.getString(5), rows.getString(6)));
                }
                return page(columns, offset, limit);
            }
        }
    }

    private <T> OdsPage<T> page(List<T> items, int offset, int limit) {
        boolean more = items.size() > limit;
        if (more) items.remove(limit);
        return new OdsPage<>(items, offset, more ? offset + limit : null);
    }

    private String ddl(Connection db, String schema, String table) throws SQLException {
        String sql = "SHOW CREATE TABLE " + quote(schema) + "." + quote(table);
        try (Statement statement = db.createStatement(); ResultSet rows = statement.executeQuery(sql)) {
            return rows.next() ? OdsDdl.safeDefinition(rows.getString(2)) : null;
        }
    }

    static String quote(String name) {
        return "`" + name.replace("`", "``") + "`";
    }
}
