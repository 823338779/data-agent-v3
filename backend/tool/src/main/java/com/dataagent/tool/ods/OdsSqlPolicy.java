package com.dataagent.tool.ods;

import com.dataagent.model.ods.OdsPreparedSql;
import java.nio.charset.StandardCharsets;
import java.util.function.Function;
import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.select.Select;

public class OdsSqlPolicy {
    public OdsPreparedSql prepare(String schema, String sql, int limit, Function<String, String> resolveTable) {
        if (limit < 1 || limit > 500) throw new OdsException("ODS_LIMIT_INVALID", "查询行数须在 1 到 500 之间");
        if (sql == null || sql.isBlank() || sql.getBytes(StandardCharsets.UTF_8).length > 32768) {
            throw new OdsException("ODS_SQL_SIZE", "请提供一条不超过 32 KiB 的 SELECT 查询");
        }
        String statement = sql.strip();
        if (statement.endsWith(";")) statement = statement.substring(0, statement.length() - 1);
        checkTokens(statement);
        try {
            Statement parsed = CCJSqlParserUtil.parse(statement, parser -> parser.withTimeOut(2500));
            if (!(parsed instanceof Select select)) throw unsupported();
            return OdsSelectRenderer.render(select, schema, limit, resolveTable);
        } catch (JSQLParserException error) {
            throw new OdsException("ODS_SQL_SYNTAX", "无法解析查询，请简化为单条 SELECT");
        }
    }

    // 解析器会忽略部分注释，必须先在字面量和标识符外排除提示、脚本及多语句。
    private void checkTokens(String sql) {
        char quote = 0;
        int depth = 0;
        for (int i = 0; i < sql.length(); i++) {
            char c = sql.charAt(i);
            if (c == '\\' || c == 0) throw unsupported();
            if (quote != 0) {
                if (c == quote) quote = 0;
            } else if (c == '\'' || c == '`') {
                quote = c;
            } else if (";@#?$\":".indexOf(c) >= 0 || sql.startsWith("/*", i) || sql.startsWith("--", i)
                    || sql.startsWith("//", i)) {
                throw unsupported();
            } else if (c == '(' && ++depth > 64) {
                throw unsupported();
            } else if (c == ')') {
                depth--;
            }
        }
        if (quote != 0 || depth != 0) throw unsupported();
    }

    static OdsException unsupported() {
        return new OdsException("ODS_SQL_UNSUPPORTED", "只支持单条只读 SELECT，请移除注释、扩展子句或不支持的函数");
    }
}
