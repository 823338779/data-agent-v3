package com.dataagent.model.metric;

import tools.jackson.databind.JsonNode;

public record QueryScope(String environmentId, String environmentName, String buildId, JsonNode businessTimezone) {}
