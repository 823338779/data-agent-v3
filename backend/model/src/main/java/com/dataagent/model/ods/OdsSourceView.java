package com.dataagent.model.ods;

import java.util.UUID;

public record OdsSourceView(UUID id, String name, String host, int port, String schema, String username,
        boolean passwordConfigured, long configVersion, long scopeVersion) {}
