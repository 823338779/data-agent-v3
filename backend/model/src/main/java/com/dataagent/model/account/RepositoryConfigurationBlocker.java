package com.dataagent.model.account;

import com.fasterxml.jackson.annotation.JsonProperty;

public record RepositoryConfigurationBlocker(String sessionId, String title, @JsonProperty("repository") String repositoryName, String status) { }
