package com.dataagent.app.account;

import com.dataagent.model.account.AccountFailure;
import com.dataagent.model.account.AccountToolContext;

import org.junit.jupiter.api.Test;

import java.util.Base64;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class TokenCipherTest {
    @Test
    void encryptsWithFreshNonceAndBindsCiphertextToAccount() {
        TokenCipher cipher = new TokenCipher(Base64.getEncoder().encodeToString(new byte[32]));
        UUID userId = UUID.randomUUID();
        String first = cipher.encrypt(userId, "private-gitea-token");
        String second = cipher.encrypt(userId, "private-gitea-token");
        assertThat(first).doesNotContain("private-gitea-token").isNotEqualTo(second);
        assertThat(cipher.decrypt(userId, first)).isEqualTo("private-gitea-token");
        assertThatThrownBy(() -> cipher.decrypt(UUID.randomUUID(), first))
                .isInstanceOf(AccountFailure.class)
                .hasMessage("服务端凭据配置不可用，请联系管理员。");
    }

    @Test
    void missingOrInvalidMasterKeyFailsOnlyWhenCredentialsAreUsed() {
        TokenCipher cipher = new TokenCipher("");
        assertThatThrownBy(() -> cipher.encrypt(UUID.randomUUID(), "token"))
                .isInstanceOf(AccountFailure.class);
        assertThatThrownBy(() -> new TokenCipher("invalid").encrypt(UUID.randomUUID(), "token"))
                .isInstanceOf(AccountFailure.class);
    }

    @Test
    void accountContextDoesNotPrintCredential() {
        var context = new AccountToolContext(UUID.randomUUID(), "team/repo", "do-not-print", 2, null);
        assertThat(context.token()).isEqualTo("do-not-print");
        assertThat(context.toString()).doesNotContain("do-not-print");
    }
}
