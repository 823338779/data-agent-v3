package com.dataagent.model.ods;

public record OdsEndpoint(String host, int port, boolean allowPlaintext) {}
