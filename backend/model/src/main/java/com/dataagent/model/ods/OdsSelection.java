package com.dataagent.model.ods;

import java.util.UUID;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Positive;

public record OdsSelection(@NotNull UUID dataSourceId, @Positive long scopeVersion) {}
