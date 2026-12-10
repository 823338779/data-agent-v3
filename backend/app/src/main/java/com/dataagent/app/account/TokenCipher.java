package com.dataagent.app.account;

import com.dataagent.model.account.AccountException;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.UUID;

/** 凭据密文绑定用户，缺少部署密钥只影响凭据操作。 */
@Component
public class TokenCipher {
    private static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private final String encryptionKeyBase64;
    private final SecureRandom random = new SecureRandom();

    public TokenCipher(@Value("${app.account.token-encryption-key:}") String encryptionKeyBase64) {
        this.encryptionKeyBase64 = encryptionKeyBase64;
    }

    public String encrypt(UUID userId, String token) {
        byte[] nonce = new byte[NONCE_BYTES];
        random.nextBytes(nonce);
        try {
            Cipher cipher = cipher(Cipher.ENCRYPT_MODE, userId, nonce);
            return "v1:" + Base64.getEncoder().encodeToString(nonce) + ":"
                    + Base64.getEncoder().encodeToString(cipher.doFinal(token.getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException | IllegalArgumentException exception) {
            throw unavailable();
        }
    }

    public String decrypt(UUID userId, String ciphertext) {
        String[] parts = ciphertext.split(":", -1);
        if (parts.length != 3 || !"v1".equals(parts[0])) throw unavailable();
        try {
            byte[] nonce = Base64.getDecoder().decode(parts[1]);
            if (nonce.length != NONCE_BYTES) throw unavailable();
            Cipher cipher = cipher(Cipher.DECRYPT_MODE, userId, nonce);
            return new String(cipher.doFinal(Base64.getDecoder().decode(parts[2])), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException | IllegalArgumentException exception) {
            throw unavailable();
        }
    }

    private Cipher cipher(int mode, UUID userId, byte[] nonce) throws GeneralSecurityException {
        byte[] key = Base64.getDecoder().decode(encryptionKeyBase64);
        if (key.length != 32) throw unavailable();
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(mode, new SecretKeySpec(key, "AES"), new GCMParameterSpec(TAG_BITS, nonce));
        cipher.updateAAD(userId.toString().getBytes(StandardCharsets.UTF_8));
        return cipher;
    }

    private AccountException unavailable() {
        return new AccountException(503, "CREDENTIAL_STORAGE_UNAVAILABLE", "服务端凭据配置不可用，请联系管理员。");
    }
}
