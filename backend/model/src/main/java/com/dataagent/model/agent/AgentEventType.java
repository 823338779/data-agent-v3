package com.dataagent.model.agent;

/**
 * Agent 对外发布的流式执行事件。
 */
public enum AgentEventType {
    /** 已受理提问，尚未发起第一次模型调用。 */
    STARTED,
    /** 开始本次迭代的模型请求。 */
    MODEL_STARTED,
    /** 模型生成了一段可向用户展示的增量思考过程。 */
    REASONING_DELTA,
    /** 模型生成了一段可向用户展示的增量正文。 */
    TEXT_DELTA,
    /** 本次模型调用已完成，携带聚合后的正文。 */
    MODEL_COMPLETED,
    /** 工作流节点开始、待答或结束。 */
    WORKFLOW_NODE,
    /** 发起模型请求前的上下文压缩进度。 */
    CONTEXT_COMPRESSION,
    /** 即将处理模型请求的一次工具调用。 */
    TOOL_STARTED,
    /** 已保存该工具调用的回执，可能包含执行错误。 */
    TOOL_COMPLETED,
    /** 工作流接管后，原批次剩余调用未执行。 */
    TOOL_SKIPPED,
    /** 运行结束，具体原因由终态字段给出。 */
    COMPLETED,
    /** 运行失败，携带可展示的错误说明。 */
    ERROR
}
