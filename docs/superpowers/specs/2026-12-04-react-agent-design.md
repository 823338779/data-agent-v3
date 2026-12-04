# 本地 ReAct Agent 设计

## 目标与边界

按用户选定的核心范围，实现模型决策、工具执行、结果回填的循环，以及会话记忆和执行状态。参考 java2ai 的 ReAct 行为，不依赖 Spring AI Alibaba、Graph 或其他 Agent 框架。

使用现有 Java 17、Spring Boot 4.2.0、Spring AI 2.1.0。模型由调用者通过 Spring AI `ChatModel` 注入；第一版不绑定供应商，不增加 HTTP 业务接口、Hooks、拦截器、结构化输出或流式事件。

## 实现选择

1. 本地直接调用 `ChatModel`，显式控制工具循环：采用，便于验证轮次、状态与工具消息配对。
2. 使用 Spring AI `ChatClient` 自动工具循环：放弃，循环控制不在本地实现内。
3. 重建完整 Graph 运行时：放弃，超出第一版范围。

## 接口与行为

- `ReactAgent.builder().name(...).model(...).systemPrompt(...).tools(...).maxIterations(...).build()`。
- 工具复用 Spring AI `ToolCallback`、`@Tool` 定义与 JSON 参数转换；本地按模型声明的顺序执行每轮全部工具，保留调用 ID、工具名、结果及错误标记。
- `call(input)` 返回最终 `AssistantMessage`；`invoke(input)` 返回 `AgentExecutionResult`，含 Agent 名、threadId、完整消息、模型调用次数和停止状态。
- 无 threadId 时无跨调用记忆；带 threadId 的重载延续该 Agent 实例内对应会话。同一会话串行更新，不同会话可并发。`clearMemory(threadId)` 清空历史。
- 每次模型调用计一轮，默认最多 10 轮。最后一轮仍完成其工具响应；`invoke` 在达到上限时返回 `ITERATION_LIMIT`，`call` 则抛带状态的 `AgentExecutionException`，不伪造最终回答。
- 未注册工具、JSON 参数错误和工具运行异常转换为带错误标记的工具结果，由模型决定是否重试。
- 模型失败或无效响应抛 `AgentExecutionException`，携带 `FAILED` 状态与已完成的消息；保留已执行工具的记录，不自动重试其副作用。明确标记为 TRUNCATED 或 FILTERED 的响应在执行工具前拒绝，未提供停止元数据的模型保持兼容。
- 工具调用批次先校验 ID、名称、类型与 ID 唯一性，避免执行半批工具后发现协议错误。
- 仅支持普通工具回填循环；注册 `returnDirect` 或 `requiresConfirmation` 工具时明确拒绝，避免静默忽略元数据。
- 记忆仅存在进程内，不持久化、不裁剪；清理历史会释放消息，实例销毁会释放会话目录。返回结果与模型输入不共享内部记忆列表。

## 验收

使用确定性 `ChatModel` 替身替代外部网络，真实执行 Spring AI 工具回调。覆盖直接回答、多个工具、多轮依赖、错误恢复、最大轮次、协议错误、模型失败后的状态、同会话记忆与清理、跨会话隔离和并发。

JDK 17 执行 `mvnw.cmd clean verify`；项目继续无需真实模型凭据即可测试和启动。README 提供接入真实 `ChatModel` 的使用示例，明确未经真实模型联网验证。

参考：[Agents](https://www.java2ai.com/docs/1.x/frameworks/agent-framework/tutorials/agents/)、[Spring AI Tool Calling](https://docs.spring.io/spring-ai/reference/api/tools.html)。
