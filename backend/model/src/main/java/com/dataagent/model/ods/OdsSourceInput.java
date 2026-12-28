package com.dataagent.model.ods;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import java.util.UUID;

public record OdsSourceInput(UUID id, Long expectedVersion, String name, String host, int port,
        String schema, String username, @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String password,
        @JsonSetter(nulls = Nulls.AS_EMPTY) boolean useEmptyPassword) {
    @Override
    public String toString() {
        return "OdsSourceInput[redacted]";
    }
}
