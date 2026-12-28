package com.dataagent.model.ods;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.UUID;

@JsonInclude(JsonInclude.Include.NON_NULL)
public record OdsBinding(UUID dataSourceId, Long scopeVersion, String name, String schema, boolean invalid) {
    public static final String CONTEXT_KEY = "ods.binding";
}
