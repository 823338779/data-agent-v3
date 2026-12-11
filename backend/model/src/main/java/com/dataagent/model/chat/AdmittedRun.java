package com.dataagent.model.chat;

import com.dataagent.model.persistence.RunStartContext;
import java.util.Map;

public record AdmittedRun(Map<String, Object> toolContextValues, RunStartContext runStartContext) {}
