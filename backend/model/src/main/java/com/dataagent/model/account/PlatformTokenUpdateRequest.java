package com.dataagent.model.account;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

public record PlatformTokenUpdateRequest(@NotBlank @JsonProperty("token") String platformToken, @NotNull @JsonProperty("expectedVersion") Long expectedConfigVersion) {
    @Override public String toString() { return "PlatformTokenUpdateRequest[token=[REDACTED]]"; }
}
