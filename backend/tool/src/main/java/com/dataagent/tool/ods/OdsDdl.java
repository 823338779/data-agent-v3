package com.dataagent.tool.ods;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class OdsDdl {
    private static final Pattern CREATE = Pattern.compile("(?i)^CREATE\\s+TABLE\\s+`(?:[^`]|``)+`\\s*\\(");
    private static final Pattern ENGINE = Pattern.compile("(?i)\\s*ENGINE\\s*=\\s*OLAP\\b");

    private OdsDdl() {}

    // 只取列定义和原生引擎声明。分区、分桶和键从结构化目录读取。
    static String safeDefinition(String raw) {
        Matcher create = CREATE.matcher(raw);
        if (!create.find()) return null;
        int depth = 1;
        char quote = 0;
        for (int i = create.end(); i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (quote != 0) {
                if (c == '\\') i++;
                else if (c == quote) quote = 0;
            } else if (c == '\'' || c == '"' || c == '`') {
                quote = c;
            } else if (c == '(') {
                depth++;
            } else if (c == ')' && --depth == 0) {
                Matcher engine = ENGINE.matcher(raw).region(i + 1, raw.length());
                return engine.lookingAt() ? raw.substring(0, engine.end()) : null;
            }
        }
        return null;
    }
}
