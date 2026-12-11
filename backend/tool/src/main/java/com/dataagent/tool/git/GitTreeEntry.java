package com.dataagent.tool.git;

import java.nio.charset.StandardCharsets;

record GitTreeEntry(String path, String type, String objectSha) {
    boolean directory() { return "directory".equals(type); }
    byte[] sortKey() {
        return (directory() ? path + "/" : path).getBytes(StandardCharsets.UTF_8);
    }
}
