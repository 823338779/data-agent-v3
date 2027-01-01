package com.dataagent.tool.sandbox;

import com.dataagent.model.sandbox.SandboxResult;
import java.util.UUID;

public interface SandboxExecutor {
    SandboxResult execute(UUID userId, String sessionId, String code);
}
