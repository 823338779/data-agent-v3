package com.dataagent.model.account;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

public record RepositoryConfigurationRequest(@NotBlank @JsonProperty("repository") String repositoryInput, @JsonProperty("token") String giteaToken, @NotNull @JsonProperty("expectedVersion") Long expectedConfigVersion) {
    @Override public String toString() {
        return "RepositoryConfigurationRequest[repository=" + repositoryInput + ", token=[REDACTED], expectedVersion="
                + expectedConfigVersion + "]";
    }
}
