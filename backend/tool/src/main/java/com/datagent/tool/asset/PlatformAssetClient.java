package com.datagent.tool.asset;

import java.util.Map;
import java.util.UUID;
import tools.jackson.databind.JsonNode;

/** 在服务端解析部署及调用平台的结构化资产能力。 */
public interface PlatformAssetClient {
    UUID activeBuild(UUID environmentId);
    JsonNode call(String tool, Map<String, Object> args);

    final class Failure extends IllegalStateException {
        /** 平台公开的业务错误码。 */
        private final String code;

        public Failure(String code, String message) {
            super(message);
            this.code = code;
        }

        public String code() { return code; }
    }
}
