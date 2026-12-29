package com.dataagent.app.ods;

import com.dataagent.model.account.AccountException;
import java.net.SocketTimeoutException;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 只在执行失败后核对诊断中的名称，避免把 JDBC 消息中的数据和连接信息送给模型。 */
final class StarRocksSqlError {
    private static final String NAME = "[\\p{L}_][\\p{L}\\p{N}_]{0,63}";
    private static final Pattern SQL_NAME = Pattern.compile(
            "(?is)'[^']*'|\"[^\"]*\"|/\\*.*?\\*/|(?:--|#)[^\\r\\n]*|\\b(?:FROM|JOIN)\\s+\\S+|\\b(" + NAME + ")\\b");
    private static final String COLUMN = "'(?:`[^`']{1,64}`\\.){0,3}`?(" + NAME + ")`?'";
    private static final Pattern COLUMN_ERROR = Pattern.compile("Column " + COLUMN + " (is ambiguous|cannot be resolved)");
    private static final Pattern DUPLICATE_ALIAS = Pattern.compile("Not unique table/alias: '(" + NAME + ")'");
    private static final String GROUP_BY = " must be an aggregate expression or appear in GROUP BY clause";
    private static final Pattern UNGROUPED_COLUMN = Pattern.compile(COLUMN + GROUP_BY);
    private static final Pattern BAD_POSITION = Pattern.compile(
            "(?i)(ORDER BY|GROUP BY) position \\d+ is not in select list");
    private static final String DATE_UNITS = "date_trunc function can't support argument other than year|quarter|month|week|day";
    private static final Pattern SYNTAX = Pattern.compile(
            "Getting syntax error (?:at|from) line (\\d{1,5}), column (\\d{1,6})\\b");
    private static final Pattern FUNCTION = Pattern.compile("No matching function with signature: ([a-zA-Z_]{1,32})\\((.{0,256})\\)");
    private static final String TYPE = "(?:tinyint|smallint|int|bigint|largeint|float|double|decimal(?:32|64|128)?"
            + "|boolean|date|datetime|time|char|varchar|null)(?:\\(\\d{1,5}(?:, ?\\d{1,2})?\\))?";
    private static final Pattern ARGUMENT_TYPES = Pattern.compile("(?i)" + TYPE + "(?:, ?" + TYPE + "){0,7}");

    static AccountException from(SQLException error, String sql) {
        for (Throwable cause : error) {
            if (cause instanceof SQLTimeoutException || cause instanceof SocketTimeoutException) {
                return new AccountException(400, "ODS_TIMEOUT", "访问上游数据源超时，请缩小查询范围或稍后重试");
            }
        }
        return switch (error.getErrorCode()) {
            case 1045 -> new AccountException(400, "ODS_AUTH_FAILED", "上游数据源账号认证失败");
            case 1044, 1142, 1143, 1227, 5203 -> new AccountException(400, "ODS_FORBIDDEN", "上游数据源账号无权执行该操作");
            case 1049, 5501 -> new AccountException(400, "ODS_SCHEMA_NOT_FOUND", "在上游数据源中找不到指定的 schema");
            case 3024 -> new AccountException(400, "ODS_TIMEOUT", "上游数据源查询超时，请缩小范围");
            default -> sql == null
                    ? new AccountException(400, "ODS_CONNECT_FAILED", "无法连接到上游数据源，请检查主机、端口和网络")
                    : new AccountException(400, "ODS_QUERY_FAILED", queryMessage(error, sql));
        };
    }

    private static String queryMessage(SQLException error, String sql) {
        int number = error.getErrorCode();
        if (number == 1064 || number == 1066) {
            String detail = describe(error.getMessage(), sql);
            if (detail != null) return "StarRocks " + number + " · " + detail + "。请核对后再调用 ods_query。";
        }
        return "StarRocks " + number + " · SQL 执行失败，请核对语句和数据库权限";
    }

    private static String describe(String message, String sql) {
        if (message == null) return null;
        Matcher syntax = SYNTAX.matcher(message);
        if (syntax.lookingAt()) {
            return "语法错误，位置为执行时 SQL 的第 " + syntax.group(1) + " 行、第 " + syntax.group(2)
                    + " 列。请检查 StarRocks 语法、括号和关键字";
        }

        String detail = analysisDetail(message);
        if (detail.startsWith("Cannot convert ColumnRefOperator to Expr")) {
            return "生成执行计划失败，请尝试拆分聚合或去掉不必要的排序";
        }
        Matcher column = COLUMN_ERROR.matcher(detail);
        if (column.matches() && mentions(sql, column.group(1))) {
            String field = "Column '" + column.group(1) + "' ";
            return column.group(2).equals("is ambiguous")
                    ? field + "is ambiguous. 请用表别名限定同名字段"
                    : field + "cannot be resolved. 请用 DESC 核对字段名，并检查表别名和子查询输出列";
        }
        Matcher alias = DUPLICATE_ALIAS.matcher(detail);
        if (alias.matches() && mentions(sql, alias.group(1))) {
            return "表别名 '" + alias.group(1) + "' 重复，请为各表指定不同别名";
        }
        if (detail.endsWith(GROUP_BY)) {
            Matcher ungrouped = UNGROUPED_COLUMN.matcher(detail);
            String subject = ungrouped.matches() && mentions(sql, ungrouped.group(1))
                    ? "字段 '" + ungrouped.group(1) + "'" : "非聚合表达式";
            return subject + " 必须参与聚合或出现在 GROUP BY 中，请按目标粒度调整";
        }
        Matcher function = FUNCTION.matcher(detail);
        if (function.matches()) {
            String name = function.group(1).toUpperCase(Locale.ROOT);
            if (!mentions(sql, name)) return null;
            String types = function.group(2);
            String signature = ARGUMENT_TYPES.matcher(types).matches() ? name + "(" + types + ")" : name;
            return signature + " 没有匹配的函数签名，请核对参数个数、顺序和类型";
        }
        Matcher position = BAD_POSITION.matcher(detail);
        if (position.matches()) {
            return position.group(1).toUpperCase(Locale.ROOT) + " 引用的列序号超出输出列范围，请改用对应的列名或表达式";
        }
        return switch (detail) {
            case "WHERE clause cannot contain aggregations" -> "WHERE 不能包含聚合函数，请将聚合结果的过滤条件移到 HAVING";
            case "GROUP BY clause cannot contain aggregations" -> "GROUP BY 不能包含聚合函数，请按非聚合表达式分组";
            case "Unsupported nest aggregation function inside aggregation" -> "聚合函数不能嵌套，请用子查询分层聚合";
            case "Operands have unequal number of columns" -> "UNION 两侧列数不同，请对齐各分支的输出列";
            case "date_trunc requires first parameter must be a string constant" -> "DATE_TRUNC 的第一个参数必须是时间单位字符串常量";
            case DATE_UNITS -> "DATE_TRUNC 时间单位无效，DATE 可用 year、quarter、month、week、day";
            case DATE_UNITS + "|hour|minute|second" ->
                    "DATE_TRUNC 时间单位无效，DATETIME 可用 year、quarter、month、week、day、hour、minute、second";
            default -> null;
        };
    }

    private static boolean mentions(String sql, String name) {
        Matcher token = SQL_NAME.matcher(sql);
        while (token.find()) {
            if (name.equalsIgnoreCase(token.group(1))) return true;
        }
        return false;
    }

    private static String analysisDetail(String message) {
        String detail = message.lines().findFirst().orElse("");
        String marker = "Detail message: ";
        int start = detail.indexOf(marker);
        if (detail.startsWith("Getting analyzing error") && start >= 0) {
            detail = detail.substring(start + marker.length());
        }
        return detail.endsWith(".") ? detail.substring(0, detail.length() - 1) : detail;
    }
}
