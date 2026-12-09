# Agent Hook 与 Interceptor

接口和执行顺序参考 [Spring AI Alibaba 2.1.0.1](https://github.com/alibaba/spring-ai-alibaba/tree/v2.1.0.1/spring-ai-alibaba-agent-framework/src/main/java/com/alibaba/cloud/ai/graph/agent)。当前工程保留自己的 React 循环、SSE 和持久化实现。

## 注册与生命周期

`ReactAgent.Builder.tools(...)` 声明这个 Agent 能使用的完整工具清单，列表和可变参数重载都替换此前清单；默认没有工具。`build()` 保存不可变副本，后续修改 Builder 不影响已构建 Agent。工具名称不能重复，不支持 `returnDirect`。模型默认选项不能配置工具回调，统一移到 Builder，避免供应商客户端在空请求上回退到默认工具。

工程支持的 OpenAI Responses/Chat Completions 选项也遵守这个边界：模型默认选项和拦截器都不能提供 `hostedTools`，或通过 `extraBody` 的 `tools`、`functions`、`web_search_options`、`plugins` 另行声明工具。托管工具没有本地 ToolCallback，本版本不支持。其他供应商扩展参数仍保留；接入新的供应商工具入口时必须在运行时补充相应约束，不能借扩展参数开放工具。

`toolCallListeners(...)` 与 `toolExecutionExceptionProcessor(...)` 也在 Agent Builder 配置。`AgentToolCallingManager` 是可共用的无状态执行器。`executeToolCalls(options, assistant, interceptors, executionContext, lifecycle)` 使用当次有效选项中的工具和公开上下文，执行助手消息中的调用，按原调用顺序返回一条包含整批回执的 `ToolResponseMessage`。`ToolCallLifecycle` 单独传入监听器、异常处理器及回执写入函数。ReactLoop 将当前 Run 的 SSE 监听器与 Agent 监听器组合。`afterToolCall(context, outcome)` 通过 `outcome.getRequest()` 读取原始请求。

`ask_user` 和 `startWorkFlow` 都必须显式声明。应用的聊天装配提供业务工具和 `ask_user`；有可用图时再提供 `startWorkFlow`。工作流节点通过自己的 Builder 清单覆盖工具。`StartWorkflowTool` 只维护目录和解析参数，独立调用由 ReactLoop 分派到当前 Run 的工作流；普通工具链不能通过改名启动工作流或暂停问答。

工作流 Agent 通过 `instruction(...)` 编写用户消息模板，以 `{字段名}` 引用当前节点的业务数据。下面的计划节点读取 `spec`，完成后把回答写入 `plan`。

```java
ReactAgent planner = agents.get().name("planner")
        .instruction("根据以下需求制定 dbt 模型开发计划：\n{spec}").outputKey("plan").build();
graph.addNode("plan", planner.asNode());
```

模板引用顶层业务字段，字段名由英文字母、数字和下划线组成，以字母或下划线开头。缺失字段展开为空文本，字段值中的花括号按原文传给模型。每次进入节点时生成一次用户消息，暂停后从快照里的原消息继续。重新生成计划时，已有的 `plan` 会保留到本次回答完成。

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
- 普通聊天调用 `ask_user` 时，`state.system.pendingQuestion` 保存问题，`state.system.messages` 保存模型发起的工具批次。收到匹配的回答后，运行时将原文作为该调用的工具结果，并执行同批其余工具。
- 暂停时，运行时在原助手消息的 `runtime.allowedToolNames` metadata 中保存实际模型请求的有效工具名称，覆盖模型或 Hook 同名元数据。聊天和节点恢复时使用该范围与当前 Agent 清单的交集，整批验证后才执行剩余工具，并使用新 Run 的上下文和生命周期。
- 旧待答快照缺少范围但仍有其他工具，或原工具已从 Agent 撤下时，本次 Run 失败并提示新建会话，任何剩余工具都不执行。原问题和草稿保留；工作流重新回到 WAITING。只有问题、没有其他调用的旧批次仍可恢复。恢复声明后可再次回答同一个问题。
- `state.businessData` 是应用 Hook 自主管理的 JSON 值，例如报表口径、分组或校验标记。后续 Hook 共享它；成功提交后的快照供下一次 Run 恢复。框架不解释业务键，即使业务键叫 `messages` 或 `modelIteration`。失败 Run 不替换上一份成功快照。
- `modelIteration`、`modelOptions` 和认证/请求上下文只在当前 Run 使用，不从 checkpoint 跨 Run 恢复。消息元数据保留历史轮次。账号、会话与 Run 的标识是外层记录或请求元数据，不写入业务容器。

数据库将工作消息、聊天待答问题和业务数据分别写入 `chat_checkpoint.model_messages`、`pending_question`、`business_data` 三列（JSONB），统一用 Fastjson2 序列化和反序列化。没有待答问题时，`pending_question` 为 SQL NULL。消息按固定角色和片段类型恢复。

Hook 也可通过 `getModelInterceptors()`、`getToolInterceptors()` 提供配套拦截器。模型和工具分别按名称合并：显式注册优先，Hook 提供的同名项跳过，其余按 Hook 注册顺序追加。

共享的 Hook/Interceptor 不存储当前 Agent、会话或运行状态。Hook 通过 `RunnableConfig.threadId()` 读取会话标识。`metadata()` 返回只读 Map，`metadata(key)` 返回该键的 Optional 值。`ModelRequest.context` 是本轮 `state.data()` 与 config metadata 的合并副本，同名键由 metadata 覆盖；Hook 写入的业务状态可在其中读取，对该 Map 的改动不自动回写工作状态。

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

并发备用请求以最终被接受的响应为准，失败或落选的分支不能改变执行范围。运行时通过响应 metadata 的临时 `runtime.modelRequestId` 关联来源；多路拦截器重建响应时应保留 metadata。来自不同工具配置或上下文的响应不能混合成一个工具批次。主流尚未输出响应时的 `onErrorResume` 切换仍受支持。

拦截器用全新 options 选择工具时，运行时仍合并本轮账号、仓库等公开工具上下文；请求提供的字段可覆盖同名业务字段，Agent 名称、会话和执行时的 Run 标识由当前运行绑定。

聊天和节点遵循同一上限：拦截器只能选择 Builder 已声明的名称，同名回调始终使用声明时的实现和定义，外来名称被过滤。空 options 或空回调列表表示没有工具。修改 Spring AI 选项时用 `options.mutate().toolCallbacks(List.of(selectedTool)).build()` 替换清单；Spring AI 自身的可变参数重载会追加。模型短路和 `afterModel` 修改后的工具批次也会在任何工具副作用前整体校验。

工具拦截器继承 `ToolInterceptor`，实现 `interceptToolCall(ToolCallRequest, ToolCallHandler)`。它可以改参数、包装结果、短路或显式重试。基础 handler 正常返回 `success(...)`，状态为 `SUCCESS`；普通工具异常和未注册工具返回 `error(...)`，因此拦截器可检查 `response.isError()` 决定重试。

`ToolExecutionException` 按上游的特殊分支交给 `ToolExecutionExceptionProcessor`，处理文本包装为 `of(...)`，不自动标记 error。默认处理器为 `DefaultToolExecutionExceptionProcessor(alwaysThrow=false)`，可在 ReactAgent Builder 配置处理器。客户端断开时，已受理 Run 的工具仍按正常规则执行、提交回执。回执使用模型原始调用的 ID 和名称配对，在整条链返回后提交一次。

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

摘要按 `beforeModel` 阶段的工作消息和工具定义判断阈值，不会为 token 估算执行拦截链；临时技能目录不计入摘要阈值，也不进入摘要输入或 checkpoint。
