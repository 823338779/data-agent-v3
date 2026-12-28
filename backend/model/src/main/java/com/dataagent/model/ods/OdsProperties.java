package com.dataagent.model.ods;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("app.ods")
public record OdsProperties(@DefaultValue List<OdsEndpoint> endpoints) {}
