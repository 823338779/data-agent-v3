package com.datagent.assets;

import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** 为会话环境选择器提供平台当前可见的环境。 */
@RestController
@RequiredArgsConstructor
public class EnvironmentController {
    private static final String ENVIRONMENTS = "/api/environments";
    /** 使用当前账号绑定查询可选环境的客户端。 */
    private final MetricPlatformClient platform;

    @GetMapping(ENVIRONMENTS)
    public List<MetricPlatformClient.Environment> environments() {
        return platform.environments();
    }
}
