package com.dataagent.model.sandbox;

import java.util.List;

public record SandboxResult(int exitCode, String stdout, String stderr, List<SandboxFile> files) {
}
