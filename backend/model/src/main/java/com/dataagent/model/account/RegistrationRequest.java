package com.dataagent.model.account;

import jakarta.validation.constraints.NotNull;

public record RegistrationRequest(@NotNull String username, @NotNull String password) {
    @Override public String toString() { return "Registration[username=" + username + ", password=[REDACTED]]"; }
}
