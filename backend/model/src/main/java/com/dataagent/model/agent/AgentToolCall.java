package com.dataagent.model.agent;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonInclude;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.NoArgsConstructor;

/** 供 SSE 与历史详情展示的工具调用，完成时附带执行结果。 */
@Data
@NoArgsConstructor
@AllArgsConstructor
public class AgentToolCall {
    /** 模型生成的调用 ID，在所属助手消息内唯一。 */
    @JsonProperty("id")
    private String toolCallId;
    /** 与工具注册表匹配的名称。 */
    @JsonProperty("name")
    private String toolName;
    /** 模型提供的原始参数 JSON 字符串。 */
    @JsonProperty("arguments")
    private String argumentsJson;
    /** 可展示的工具返回值，开始事件中为空。 */
    @JsonProperty("result")
    private String resultText;
    /** 已返回的结果是否表示工具执行失败。 */
    @JsonProperty("error")
    private boolean toolExecutionFailed;
    /** 从开始处理工具请求到取得结果的耗时，单位为毫秒。 */
    private Long durationMs;
    /** 仅工作流节点内的调用携带所属访问 ID。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private String visitId;

    public AgentToolCall(String id, String name, String arguments, String result, boolean error, Long durationMs) {
        this(id, name, arguments, result, error, durationMs, null);
    }
}
