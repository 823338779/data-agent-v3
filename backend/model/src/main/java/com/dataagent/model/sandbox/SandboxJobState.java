package com.dataagent.model.sandbox;

public record SandboxJobState(SandboxJobStatus status, String failureLog) {
}
