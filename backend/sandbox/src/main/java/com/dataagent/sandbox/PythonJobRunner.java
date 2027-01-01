package com.dataagent.sandbox;

import com.dataagent.model.sandbox.PythonOutput;
import com.dataagent.model.sandbox.SandboxRunRequest;

public interface PythonJobRunner {
    PythonOutput run(SandboxRunRequest request);
}
