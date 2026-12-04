package com.metricplatform.runtimeimpl.api;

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
    private boolean configured;
    /** 配置的模型名称，未指定时为空。 */
    private String model;
    /** 模型服务的请求根地址。 */
    private String baseUrl;
    /** 一次提问允许调用模型的最大轮数。 */
    private int maxIterations;
    /** 发送提问前还需补充的环境变量名。 */
    @JsonProperty("missing")
    private List<String> missingEnvironmentVariables;
    /** 聊天界面可展示的内置工具清单。 */
    private List<ChatToolDescriptor> tools;
}
