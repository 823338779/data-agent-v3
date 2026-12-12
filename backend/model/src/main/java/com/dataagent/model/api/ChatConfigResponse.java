package com.dataagent.model.api;

import java.util.List;

import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 客户端用来判断能否发送提问的配置摘要。 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class ChatConfigResponse {
    /** 服务端是否已配置可用的模型对象。 */
    @JsonProperty("configured")
    private boolean modelConfigured;
    /** 配置的模型名称，未指定时为空。 */
    @JsonProperty("model")
    private String modelName;
    /** 发送提问前还需补充的环境变量名。 */
    @JsonProperty("missing")
    private List<String> missingEnvironmentVariables;
}
