package com.metricplatform.runtimeimpl.api;

import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** HTTP 请求失败时返回给客户端的错误代码和公开说明。 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ApiError {
    /** 客户端可识别的错误代码，例如 ACTIVE_RUN。 */
    private String code;
    /** 可以直接展示给用户的错误说明。 */
    private String message;
}
