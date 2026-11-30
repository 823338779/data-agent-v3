package com.datagent.account;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class PlatformBindingPayloadTest {
    @Test void diagnosticFormattingOmitsSubmittedCredential() {
        String fixture = "test-only-credential";
        assertThat(new PlatformBindingController.Bind(fixture, 7).toString())
                .contains("7").doesNotContain(fixture);
    }
}
