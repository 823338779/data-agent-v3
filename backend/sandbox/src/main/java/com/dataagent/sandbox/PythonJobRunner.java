package com.dataagent.sandbox;

import com.dataagent.model.sandbox.PythonOutput;
import java.util.UUID;

public interface PythonJobRunner {
    PythonOutput run(UUID runId, String code, String outputPrefix);
}
