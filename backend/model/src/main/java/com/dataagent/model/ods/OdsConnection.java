package com.dataagent.model.ods;

public record OdsConnection(String host, int port, String schema, String username, String password) {
    @Override
    public String toString() {
        return "OdsConnection[redacted]";
    }
}
