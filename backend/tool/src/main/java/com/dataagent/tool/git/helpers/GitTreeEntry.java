package com.dataagent.tool.git.helpers;

import java.nio.charset.StandardCharsets;

record GitTreeEntry(String path, String type, String objectSha) {
    boolean directory() { return "directory".equals(type); }
    byte[] sortKey() {
        return (directory() ? path + "/" : path).getBytes(StandardCharsets.UTF_8);
    }

    static boolean validPath(String path) {
        if (path.isEmpty() || path.indexOf('\\') >= 0 || path.indexOf('\0') >= 0
                || path.matches("(?s)^[A-Za-z]:.*") || path.getBytes(StandardCharsets.UTF_8).length > 4096) return false;
        for (String part : path.split("/", -1)) {
            if (part.isEmpty() || ".".equals(part) || "..".equals(part)) return false;
        }
        return true;
    }
}
