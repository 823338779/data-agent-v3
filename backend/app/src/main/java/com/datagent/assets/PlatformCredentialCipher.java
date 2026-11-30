package com.datagent.assets;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

/** 绑定行和平台地址作为关联数据，防止复制密文到其他身份或其他平台。 */
@Component
class PlatformCredentialCipher {
    private static final String TRANSFORMATION = "AES/GCM/NoPadding", AES = "AES";
    private static final int NONCE_BYTES = 12, TAG_BITS = 128, KEY_BYTES = 32;
    /** 独立部署密钥，不保存在账号绑定表。 */
    private final SecretKeySpec key;
    /** 每次加密重新生成 nonce。 */
    private final SecureRandom random = new SecureRandom();

    PlatformCredentialCipher(@Value("${agent.platform.token.encryption.key:}") String setting) {
        byte[] bytes;
        try {
            bytes = Base64.getDecoder().decode(setting);
        } catch (IllegalArgumentException invalidKey) {
            bytes = new byte[0];
        }
        key = bytes.length == KEY_BYTES ? new SecretKeySpec(bytes, AES) : null;
        Arrays.fill(bytes, (byte) 0);
    }

    String encrypt(String token, String scope) {
        // 持久化独立 nonce 与认证密文。
        byte[] nonce = new byte[NONCE_BYTES];
        random.nextBytes(nonce);
        byte[] data = compute(Cipher.ENCRYPT_MODE, nonce, scope, token.getBytes(StandardCharsets.UTF_8));
        return Base64.getEncoder().encodeToString(ByteBuffer.allocate(nonce.length + data.length)
                .put(nonce).put(data).array());
    }

    String decrypt(String stored, String scope) {
        byte[] data;
        try {
            data = Base64.getDecoder().decode(stored);
        } catch (IllegalArgumentException corrupted) {
            throw unavailable();
        }
        if (data.length <= NONCE_BYTES) throw unavailable();
        return new String(compute(Cipher.DECRYPT_MODE, Arrays.copyOf(data, NONCE_BYTES), scope,
                Arrays.copyOfRange(data, NONCE_BYTES, data.length)), StandardCharsets.UTF_8);
    }

    private byte[] compute(int mode, byte[] nonce, String scope, byte[] data) {
        if (key == null) throw unavailable();
        try {
            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(mode, key, new GCMParameterSpec(TAG_BITS, nonce));
            cipher.updateAAD(scope.getBytes(StandardCharsets.UTF_8));
            return cipher.doFinal(data);
        } catch (GeneralSecurityException corruptOrUnavailable) {
            throw unavailable();
        }
    }

    private static PlatformBindingFailure unavailable() {
        return new PlatformBindingFailure(HttpStatus.SERVICE_UNAVAILABLE,
                PlatformBindingFailure.UNAVAILABLE, "指标平台凭据的加密存储不可用");
    }
}
