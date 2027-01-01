package com.dataagent.model.sandbox;

import java.time.Instant;

/** MinIO STS 签发的沙箱临时凭证。 */
public record SandboxStsCredentials(
        String accessKeyId,
        String secretAccessKey,
        String sessionToken,
        Instant expiration) {
}
