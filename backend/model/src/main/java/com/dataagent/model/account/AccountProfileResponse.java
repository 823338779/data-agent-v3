package com.dataagent.model.account;

import java.util.UUID;

public record AccountProfileResponse(UUID userId, String username) { }
