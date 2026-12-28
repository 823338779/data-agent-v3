package com.dataagent.tool.ods;

import com.dataagent.model.ods.OdsParsedQuery;
import com.dataagent.model.ods.OdsPreparedSql;
import com.dataagent.model.ods.OdsReadOperation;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import net.sf.jsqlparser.JSQLParserException;
import net.sf.jsqlparser.parser.CCJSqlParserUtil;
import net.sf.jsqlparser.statement.Statement;
import net.sf.jsqlparser.statement.select.Select;
import org.springframework.stereotype.Component;

@Component
public class OdsSqlPolicy {
    private static final String IDENT_PART = "(?:`(?:[^`]|``)+`|[^\\s'.`]+)";
    private static final String QUALIFIED_NAME = IDENT_PART + "(?:\\." + IDENT_PART + ")*";
    private static final Pattern SHOW_TABLES = Pattern.compile(
            "(?is)^SHOW\\s+(?:FULL\\s+)?TABLES(?:\\s+(?:FROM|IN)\\s+(" + QUALIFIED_NAME
                    + "))?(?:\\s+LIKE\\s+'((?:[^']|'')*)')?$");
    private static final Pattern DESCRIBE_TABLE = Pattern.compile(
            "(?is)^(?:DESC|DESCRIBE)\\s+(" + QUALIFIED_NAME + ")$");

    public OdsParsedQuery parse(String schema, String sql, int limit, Integer offset,
            Function<String, String> resolveTable) {
        if (limit < 1 || limit > 500) throw new OdsException("ODS_LIMIT_INVALID", "查询行数须在 1 到 500 之间");
        if (offset != null && (offset < 0 || offset > Integer.MAX_VALUE - 500)) {
            throw new OdsException("ODS_INVALID_ARGUMENT", "请按工具定义核对必填参数、分页及行数范围");
        }
        if (sql == null || sql.isBlank() || sql.getBytes(StandardCharsets.UTF_8).length > 32768) {
            throw new OdsException("ODS_SQL_SIZE", "请提供一条不超过 32 KiB 的只读查询");
        }
        String statement = sql.strip();
        if (statement.endsWith(";")) statement = statement.substring(0, statement.length() - 1).strip();
        checkTokens(statement);

        Matcher show = SHOW_TABLES.matcher(statement);
        if (show.matches()) {
            if (show.group(1) != null) verifySchemaRef(schema, show.group(1));
            String pattern = show.group(2) == null ? null : show.group(2).replace("''", "'");
            return new OdsParsedQuery(OdsReadOperation.SHOW_TABLES, pattern, null, null);
        }

        Matcher describe = DESCRIBE_TABLE.matcher(statement);
        if (describe.matches()) {
            String table = resolveTableName(schema, describe.group(1));
            return new OdsParsedQuery(OdsReadOperation.DESCRIBE_TABLE, null, table, null);
        }

        if (offset != null) {
            throw new OdsException("ODS_INVALID_ARGUMENT", "SELECT 查询请在 SQL 中写 OFFSET，不要传 offset 参数");
        }
        try {
            Statement parsed = CCJSqlParserUtil.parse(statement, parser -> parser.withTimeOut(2500));
            if (!(parsed instanceof Select select)) throw unsupported();
            OdsPreparedSql prepared = OdsSelectRenderer.render(select, schema, limit, resolveTable);
            return new OdsParsedQuery(OdsReadOperation.SELECT, null, null, prepared);
        } catch (JSQLParserException error) {
            throw new OdsException("ODS_SQL_SYNTAX", "无法解析查询，请使用 SHOW TABLES、DESC 表名 或单条 SELECT");
        }
    }

    private void verifySchemaRef(String schema, String raw) {
        List<String> parts = splitQualifiedName(raw);
        if (parts.size() == 1) {
            if (!schema.equals(parts.get(0))) throw schemaDenied();
            return;
        }
        if (parts.size() == 2 && "default_catalog".equals(parts.get(0)) && schema.equals(parts.get(1))) {
            return;
        }
        throw schemaDenied();
    }

    private String resolveTableName(String schema, String raw) {
        List<String> parts = splitQualifiedName(raw);
        if (parts.size() == 1) return parts.get(0);
        if (parts.size() == 2) {
            if (!schema.equals(parts.get(0))) throw schemaDenied();
            return parts.get(1);
        }
        if (parts.size() == 3) {
            if (!"default_catalog".equals(parts.get(0)) || !schema.equals(parts.get(1))) throw schemaDenied();
            return parts.get(2);
        }
        throw schemaDenied();
    }

    private List<String> splitQualifiedName(String raw) {
        List<String> parts = new ArrayList<>();
        int index = 0;
        int length = raw.length();
        while (index < length) {
            if (raw.charAt(index) == '`') {
                int end = raw.indexOf('`', index + 1);
                if (end < 0) throw unsupported();
                parts.add(identifier(raw.substring(index + 1, end)));
                index = end + 1;
            } else {
                int dot = raw.indexOf('.', index);
                int end = dot < 0 ? length : dot;
                parts.add(identifier(raw.substring(index, end)));
                index = end;
            }
            if (index < length) {
                if (raw.charAt(index) != '.' || index == length - 1) throw unsupported();
                index++;
            }
        }
        if (parts.isEmpty()) throw unsupported();
        return parts;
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

    static String identifier(String value) {
        if (value == null) throw unsupported();
        if (value.startsWith("`") && value.endsWith("`") && value.length() >= 2) {
            value = value.substring(1, value.length() - 1);
        }
        if (!value.matches("[\\p{L}\\p{N}_ -]+") || value.isBlank()) throw unsupported();
        return value;
    }

    static OdsException schemaDenied() {
        return new OdsException("ODS_SCHEMA_DENIED", "只能查询所选上游数据源指定的 schema。查表请用 SHOW TABLES，查结构请用 DESC 表名");
    }

    static OdsException unsupported() {
        return new OdsException("ODS_SQL_UNSUPPORTED", "只支持 SHOW TABLES [LIKE '模式']、DESC 表名 或单条只读 SELECT，请移除注释、扩展子句或不支持的函数");
    }
}
