# Agent Hook 与 Interceptor

接口和执行顺序参考 [Spring AI Alibaba 2.1.0.1](https://github.com/alibaba/spring-ai-alibaba/tree/v2.1.0.1/spring-ai-alibaba-agent-framework/src/main/java/com/alibaba/cloud/ai/graph/agent)。当前工程保留自己的 React 循环、SSE 和持久化实现。

## 注册与生命周期

`ReactAgent.Builder.hooks(...)` 接收 `Hook` 实现，包括 `AgentHook` 和 `ModelHook`，`interceptors(...)` 同时接收 `ModelInterceptor` 和 `ToolInterceptor`；`streamingInterceptors(...)` 注册 `StreamingModelInterceptor`。三者支持列表和可变参数。Spring 配置会分别收集这三类扩展，因此自定义实现可以用 `@Component` 注册。

Hook 和模型／工具环绕拦截器通过 `getName()` 提供名称；流式拦截器与上游一样不要求名称。Hook 按 `getOrder()` 从小到大排序，同优先级保持注册顺序；默认值为 0。调度器按类型调用生命周期方法。`AgentHook` 提供 `beforeAgent()` 和 `afterAgent()`，`ModelHook` 提供 `beforeModel()` 和 `afterModel()`。子类只需重写关心的方法，默认实现返回空更新。

一次正常完成的运行顺序：

1. `AgentHook.beforeAgent` 正序执行一次。
2. 每轮执行 `ModelHook.beforeModel`，正序合并各 Hook 返回的状态更新。
3. 执行模型拦截链，首个注册的拦截器位于最外层。
4. 助手响应写入工作状态，再逆序执行 `ModelHook.afterModel`。
5. 有工具调用时执行工具拦截链和工具，提交回执，再进入下一轮。
6. 最终回答产生后，逆序执行 `AgentHook.afterAgent`，随后提交最终状态和完成事件。

异常和迭代耗尽沿用运行时的终止流程，`afterAgent` 不是 `finally` 清理回调。SSE 断开只结束客户端订阅，已受理的 Run 继续执行并保存结果。

Hook 返回 `CompletableFuture<Map<String, Object>>`。推荐以 `Hook.BUSINESS_DATA` 返回业务字段，使用 `state.businessValue(key, type)` 读取。旧 Hook 返回的普通键仍写入业务区，后写覆盖先写。框架已有的 `Hook.MESSAGES` 操作用于追加或通过 `OverAllState.ReplaceAllWith` 替换工作消息；`SummarizationHook` 只在 `beforeModel` 压缩这部分。

### Checkpoint 的状态边界

- `state.system.messages` 是续聊时送入模型的工作消息，包含系统消息、摘要、可见历史及工具调用/回执，不等同于侧栏打开时展示的原始聊天记录。
- 普通聊天调用 `ask_user` 时，`state.system.chatPending` 保存问题，`state.system.messages` 保存模型发起的工具批次。收到匹配的回答后，运行时将原文作为该调用的工具结果，并执行同批其余工具。启动工作流的邀请也走这条路径，`chatOrigin.invitedWorkflow` 记录邀请目标。邀请提供“启动”和“不启动”两个选项。只有用户明确选择“启动”、反馈标识匹配且目标仍是当前工作流时，紧接着的模型调用才会获得 `start_workflow`。
- `state.system.workflow` 是工作流引擎的恢复快照。运行时用 `nextNode`、`pendingQuestion`（含问题标识和原工具调用 ID）、`childRef`、`child`（含游标、轮次和工具配对消息）定位恢复点。节点的数据仍由所属工作流解释，普通 Hook 不向该对象写值。
- `state.businessData` 是应用 Hook 自主管理的 JSON 值，例如报表口径、分组或校验标记。后续 Hook 共享它；成功提交后的快照供下一次 Run 恢复。框架不解释业务键，即使业务键叫 `messages`、`workflow` 或 `modelIteration`。失败 Run 不替换上一份成功快照。
- `modelIteration`、`modelOptions` 和认证/请求上下文只在当前 Run 使用，不从 checkpoint 跨 Run 恢复。消息元数据中的历史轮次和工作流子 Agent 的恢复轮次不受此限制。账号、会话与 Run 的标识是外层记录或请求元数据，不写入业务容器。

数据库将工作消息、工作流状态和业务数据分别写入 `chat_checkpoint.model_messages`、`workflow_state`、`business_data` 三列（JSONB），统一用 Fastjson2 序列化和反序列化。消息按固定角色和片段类型恢复，不启用 AutoType；不读取旧版消息编码。V17 不兼容、迁移或删除旧快照数据；迁移要求 `chat_checkpoint` 为空，有旧快照时会回滚。会话及展示用的原始聊天记录不受影响。

Hook 也可通过 `getModelInterceptors()`、`getToolInterceptors()` 提供配套拦截器。模型和工具分别按名称合并：显式注册优先，Hook 提供的同名项跳过，其余按 Hook 注册顺序追加。

共享的 Hook/Interceptor 不存储当前 Agent、会话或运行状态。Hook 从 `RunnableConfig.threadId()` 和 `metadata(...)` 获取身份。`ModelRequest.context` 是本轮 `state.data()` 与 config metadata 的合并副本，同名键由 metadata 覆盖；Hook 写入的业务状态可在其中读取，对该 Map 的改动不自动回写工作状态。

`ToolCallRequest.context` 只承载 config metadata；`getExecutionContext()` 提供可选的 `ToolCallExecutionContext`，可读取本次 `config()`、`state()`、`threadId()`。`checkpointId()` 只在配置实际提供时有值。真正调用工具时，将原工具上下文与拦截器传入的 context 合并，后者覆盖同名键。内部 SSE 和回执写入函数不会暴露给拦截器或工具。

## 环绕拦截

模型拦截器继承 `ModelInterceptor`，实现：

```java
public ModelResponse interceptModel(ModelRequest request, ModelCallHandler handler) {
    ModelRequest updated = ModelRequest.builder(request)
            .systemMessage(new SystemMessage("本次请求的系统规则"))
            .build();
    return handler.call(updated);
}
```

`ModelRequest` 将 `systemMessage` 与 `messages` 分开，另有模型 `options` 和 `context`。修改请求不会回写会话消息；`SkillsInterceptor` 每次从 Registry 获取技能列表，只修改本次请求的系统规则。

`ModelResponse` 可承载 `AssistantMessage` 或 `Flux<ChatResponse>`。当前 Agent 使用流式模型：`handler.call(request)` 返回响应流，错误也可能在订阅时出现。需要拦截流式内容、恢复错误或重试时，对该 Flux 使用 `map`、`onErrorResume`、`retryWhen` 等操作；同步 `try/catch` 无法捕获稍后发生的流错误。短路返回 `ModelResponse.of(assistantMessage)` 也会经过同一 SSE 和保存流程。

工具配置绑定实际订阅的模型请求。预先构造备用流不会覆盖主请求的配置；只有备用流真正被订阅时才切换。

工具拦截器继承 `ToolInterceptor`，实现 `interceptToolCall(ToolCallRequest, ToolCallHandler)`。它可以改参数、包装结果、短路或显式重试。基础 handler 正常返回 `success(...)`，状态为 `SUCCESS`；普通工具异常和未注册工具返回 `error(...)`，因此拦截器可检查 `response.isError()` 决定重试。

`ToolExecutionException` 按上游的特殊分支交给 `ToolExecutionExceptionProcessor`，处理文本包装为 `of(...)`，不自动标记 error。默认处理器为 `DefaultToolExecutionExceptionProcessor(alwaysThrow=false)`，可在工具管理器 Builder 配置处理器。客户端断开时，已受理 Run 的工具仍按正常规则执行、提交回执。回执使用模型原始调用的 ID 和名称配对，在整条链返回后提交一次。

`ToolCallLifecycleListener` 继续负责回执提交状态和 SSE 通知。它观察的是持久化结果，与环绕工具执行的 `ToolInterceptor` 职责不同。

## 流式生命周期

每次订阅（包括重试重新订阅）都创建独立请求副本和聚合缓冲：

1. 按注册顺序执行 `beforeStreamCall(request)`，将返回请求传给下一项。
2. 按注册顺序执行 `onStreamChunk(chunk, finalRequest)`；首项最先看到原始 chunk，返回 null 丢弃 chunk。
3. 每一层正常完成时执行 `afterStreamComplete(assistantMessage, finalRequest)`，消息由该层实际发出的 chunk 聚合。
4. 流错误触发 `onStreamError(error, finalRequest)`；错误和取消不会触发正常完成回调。前置回调失败时通知所有流式拦截器，传入本次订阅的初始请求副本。

`beforeStreamCall` 返回的请求只传递回调上下文，不改变实际发给模型的请求；实际请求应由 `ModelInterceptor` 修改。环绕拦截器短路返回助手消息时，没有模型流订阅，因此不触发流式拦截器。

Hook 可通过 `getStreamingOutputFilters()` 返回完整回复过滤器。配置后先聚合、顺序过滤整条助手回复，再发布 SSE、进入 `afterModel` 和持久化，跨 chunk 的敏感文本不会提前发送。没有过滤器时仍逐 chunk 输出。缓冲中发生错误时不发布未过滤的部分正文。

## 当前边界

这里只实现现有运行时需要的 Hook/Interceptor 契约，没有接入 Alibaba Graph 的跳转、子 Agent、动态模型路由或工具注入 API。摘要按 `beforeModel` 阶段的工作消息和工具定义判断阈值，不会为 token 估算执行拦截链；临时技能目录不计入摘要阈值，也不进入摘要输入或 checkpoint。
