package com.metricplatform.runtimeimpl.api;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 配置接口返回的可用工具说明，供客户端展示。 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ChatToolDescriptor {
    /** 模型调用工具时使用的注册名。 */
    private String name;
    /** 向用户说明该工具用途的文本。 */
    private String description;
}
