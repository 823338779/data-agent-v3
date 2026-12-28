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
        for (Throwable cause : error) {
            if (cause instanceof SQLTimeoutException || cause instanceof SocketTimeoutException) {
                return new OdsException("ODS_TIMEOUT", "访问 ODS 超时，请缩小查询范围或稍后重试");
            }
        }
        return switch (error.getErrorCode()) {
            case 1045 -> new OdsException("ODS_AUTH_FAILED", "ODS 账号认证失败");
            case 1044, 1142, 1143, 1227, 5203 -> new OdsException("ODS_FORBIDDEN", "ODS 账号无权读取指定对象");
            case 1049, 5501 -> new OdsException("ODS_SCHEMA_NOT_FOUND", "找不到指定的 ODS schema");
            case 3024 -> new OdsException("ODS_TIMEOUT", "ODS 查询超时，请缩小范围");
            default -> new OdsException("ODS_QUERY_FAILED", "ODS 查询失败，请核对字段、语法和读取权限");
        };
    }
}
