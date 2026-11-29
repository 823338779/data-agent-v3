package com.datagent.assets;

import com.datagent.tool.git.GitSourceResolver;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

/** 将指标平台的部署来源及公开错误说明适配给 Git 工具。 */
@Component
@RequiredArgsConstructor
final class PlatformGitSourceResolver implements GitSourceResolver {
    /** 提供会话环境的生效部署。 */
    private final MetricPlatformClient platform;

    @Override public Source resolve(UUID environmentId) {
        try {
            return platform.source(environmentId);
        } catch (ResponseStatusException error) {
            throw new IllegalStateException(error.getReason());
        }
    }
}
