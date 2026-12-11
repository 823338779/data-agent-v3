package com.dataagent.model.account;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.time.Instant;

public record RepositoryConfigurationResponse(@JsonProperty("repository") String repositoryName, @JsonProperty("tokenConfigured") boolean giteaTokenConfigured, boolean platformTokenConfigured, long configVersion,
                                       Instant updatedAt) { }
