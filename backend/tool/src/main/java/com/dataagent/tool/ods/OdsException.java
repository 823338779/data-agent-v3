package com.dataagent.tool.ods;

import java.net.SocketTimeoutException;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;

public class OdsException extends RuntimeException {
    private final String code;

    public OdsException(String code, String message) {
        super(message);
        this.code = code;
    }

    public String code() {
        return code;
    }

    public static OdsException database(SQLException error) {
        return database(error, null);
    }

    static OdsException database(SQLException error, String sql) {
        for (Throwable cause : error) {
            if (cause instanceof SQLTimeoutException || cause instanceof SocketTimeoutException) {
                return new OdsException("ODS_TIMEOUT", "访问上游数据源超时，请缩小查询范围或稍后重试");
            }
        }
        return switch (error.getErrorCode()) {
            case 1045 -> new OdsException("ODS_AUTH_FAILED", "上游数据源账号认证失败");
            case 1044, 1142, 1143, 1227, 5203 -> new OdsException("ODS_FORBIDDEN", "上游数据源账号无权执行该操作");
            case 1049, 5501 -> new OdsException("ODS_SCHEMA_NOT_FOUND", "在上游数据源中找不到指定的 schema");
            case 3024 -> new OdsException("ODS_TIMEOUT", "上游数据源查询超时，请缩小范围");
            default -> new OdsException("ODS_QUERY_FAILED", queryMessage(error, sql));
        };
    }

    private static String queryMessage(SQLException error, String sql) {
        int number = error.getErrorCode();
        if (sql != null && (number == 1064 || number == 1066)) {
            String detail = StarRocksSqlError.describe(error.getMessage(), sql);
            if (detail != null) return "StarRocks " + number + " · " + detail + "。请核对后再调用 ods_query。";
        }
        return "StarRocks " + number + " · SQL 执行失败，请核对语句和数据库权限";
    }
}
