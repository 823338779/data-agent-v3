# LLM 思考过程（Reasoning）实时流式返回与历史展示设计

## 1. 意图与背景

当前后端 [ModelStreamCaller.java](../../../backend/runtime/src/main/java/com/dataagent/runtime/agent/ModelStreamCaller.java) 已通过 Spring AI 2.1 的 `ReasoningPart` 接住模型的思考分片（并兼容旧版 `metadata.isThought`），但流式消费时只向前端推送了 `TextPart`（`TEXT_DELTA`），公开历史表也只保存了正文和工具调用。

本次改动的目标是将大模型输出中的思考过程实时流式推送到前端页面展示，并同步保留到公开对话历史中，使用户在等待模型推理时能实时看到思考进度，刷新页面或回看历史会话时也能查阅思考过程。

## 2. 目标、非目标与反目标

### 目标
- 后端流式调用模型时，实时提取 `ReasoningPart` 的可展示文本（优先 `text()`，为空时取 `summary()`）并通过 SSE 事件推送到前端。
- 公开历史消息持久化时保留纯文本 `ReasoningPart`，在历史详情接口中以结构化分片返回给前端。
- 流式中断或失败时，已输出的思考内容与已输出的部分正文一并保留。
- 前端支持实时流式渲染和历史回看思考过程，提供清晰的折叠/展开交互。

### 非目标
- 不修改数据库表结构（公开历史表 `chat_message.message_payload_json` 已由 `CheckpointJsonCodec` 支持 `ReasoningPart` 的编解码）。
- 不透出工作流子节点（`inWorkflow() == true`）内部的思考过程，与现行正文屏蔽策略保持一致。
- 不将供应商专有的 `OpaquePayload`、加密签名或内部属性暴露给公开历史或前端。
- 不改变模型的供应商推理参数配置（仅消费模型实际返回的推理分片）。

### 反目标
- 禁止将思考内容混入 `TEXT_DELTA` 正文或 `AssistantMessage.getText()` 中，避免污染正文校正、失败兜底文本和「复制回复」。
- 禁止破坏既有 SSE 事件契约和旧历史数据的兼容性（历史消息中没有 `reasoning` 分片时应正常渲染）。

## 3. 约束

- 遵守仓库编码规范（`AGENTS.md`）：禁止防御性编程、禁止使用 `var`、禁止内部类（Builder 除外）、纯数据模型归属 `model` module、直白表达业务逻辑。
- 兼容 Spring AI 2.1 的流式分片约定：仅推送 `StreamingParts.partIndex(part) == null || StreamingParts.isPartial(part)` 的增量分片，避免 OpenAI Responses API 等供应商在流尾发送完整 `ReasoningPart` 时造成前端内容重复。
- 兼容旧版 `metadata.isThought = true` 标记的思考分片（已在 `separateLegacyReasoning` 统一转换为 `ReasoningPart`）。

## 4. 方案对比与选择

### 方案一：独立 `REASONING_DELTA` 事件 + `reasoning` 消息分片（已选）
- **SSE 协议**：在 `AgentEventType` 新增 `REASONING_DELTA`，复用 `AgentEvent.text` 与 `iteration`。
- **历史存储**：公开历史持久化保留脱敏后的 `ReasoningPart`（仅保留 `text` / `summary`，剥离 `payload` 和 `attributes`），`ConversationViewMapper` 映射为 `kind: "reasoning"` 分片。
- **前端模型**：`MessagePart` 新增 `{ kind: 'reasoning'; iteration: number; text: string }`，渲染为可折叠卡片。
- **权衡**：契约清晰、与现有 `TEXT_DELTA` / `MessagePart` 体系完全一致，便于后续扩展；需要在前后端事件枚举、历史映射和渲染层各增加一个分支。

### 方案二：复用 `TEXT_DELTA` 并在正文或额外字段中区分（未选）
- 用 `<think>` 标签混入 `text` 会破坏 `MODEL_COMPLETED` 校正、失败部分正文保存及「复制回复」；复用 `TEXT_DELTA` 加字段则会让事件语义模糊、校验逻辑复杂。

## 5. 核心设计

### 5.1 后端事件与流式推送
- **`AgentEventType` & `AgentEvent`**（`model` module）：
  - 新增 `AgentEventType.REASONING_DELTA`。
  - 新增静态工厂方法 `AgentEvent.reasoningDelta(String sessionId, int modelIteration, String text)`。
- **`RunEventPublisher`**（`runtime` module）：
  - 新增 `void reasoningDelta(int modelIteration, String text)`。
- **`RunState`**（`runtime` module）：
  - 增加 `partialReasoning` 缓存与 `appendPartialReasoning(String)`；`clearPartialText()` 同步清空 `partialReasoning`（或提供明确的清理方法，在助手消息落库后统一清空）。
  - `partialAssistantMessage()` 在存在 `partialReasoning` 或 `partialText` 时构造包含对应 `ReasoningPart` 与 `TextPart` 的 `AssistantMessage`，保持 `getText()` 仅返回可见正文。
- **`ModelStreamCaller`**（`runtime` module）：
  - `publishReasoning = !runState.inWorkflow()`（主 Agent 非工作流轮次均推送思考增量，包括发起工具调用前及执行计划 `RUNNING` 期间的思考）。
  - `aggregateStream` 接收正文和思考两个回调；遍历 `chunk.getResult().getOutput().getParts()` 时，对满足 `StreamingParts.partIndex(part) == null || StreamingParts.isPartial(part)` 的 `ReasoningPart`，提取可展示文本（`text()` 非空取 `text()`，否则取 `summary()`），非空时调用 `onReasoningDelta`。

### 5.2 公开历史落库与视图映射
- **`HistoryMessages`**（`persistence` module）& **`PostgresConversationStore`**（`app` module）：
  - `HistoryMessages.restoreAssistant` 支持传入纯公开的推理文本列表（或 `List<ReasoningPart>`），构造消息 `parts` 时先放剥离了 `payload` 与 `attributes` 的 `ReasoningPart`（仅含可展示文本），再放 `TextPart` 和 `ToolCallPart`。
  - `PostgresConversationStore.appendAssistantMessage` 从 `AssistantMessage.getParts()` 提取可展示的推理文本传给 `HistoryMessages.restoreAssistant`，不落库供应商 `OpaquePayload` 和内部元数据。
- **`ConversationViewMapper`**（`app` module）：
  - 遍历 `AssistantMessage.getParts()` 中的 `ReasoningPart`，按顺序聚合/输出为 `kind: "reasoning"`、`iteration: modelIteration`、`text: <推理文本>`、`tool: null`、`state: null`，置于该轮 `text` 和 `tool` 分片之前。

### 5.3 前端流解析、状态管理与界面展示
- **类型与流校验**（[types.ts](../../../frontend/src/types.ts)、[stream.ts](../../../frontend/src/stream.ts)）：
  - `AgentEvent.type` 与 `eventTypes` 白名单加入 `'REASONING_DELTA'`。
  - `MessagePart` 新增 `{ kind: 'reasoning'; iteration: number; text: string }`。
- **状态归约**（[conversation.ts](../../../frontend/src/conversation.ts)）：
  - `applyAgentEvent` 处理 `REASONING_DELTA`：按 `iteration` 追加同轮 `reasoning` 分片文本（`setRoundReasoning`），并将 `phase` 保持/设为 `'model'`（或新增 `'reasoning'` 状态以便展示「正在思考」提示）。
- **界面渲染**（[App.tsx](../../../frontend/src/App.tsx)、[styles.css](../../../frontend/src/styles.css)）：
  - 新增 `ReasoningBlock` 组件，复用工具卡片的 `<details>` 轻量视觉风格，展示思考过程文本（保留换行与等宽/柔和排版）。
  - **折叠交互**：当该轮正在实时接收思考且尚未进入该轮正文/工具或结束时，默认展开并显示「思考中」状态；当该轮开始输出正文/工具或整条消息结束时自动折叠；若用户手动点击展开/收起，则尊重用户的手动状态不再自动切换；历史记录加载后默认折叠。
  - **复制行为**：`AssistantReply` 的「复制」按钮继续只拼接 `part.kind === 'text'`，不包含思考过程。

## 6. 留给实施阶段细化的事项

- 具体单测与集成测试清单（`ModelStreamCaller` / `ChatRuntimeTest` / `HistoryMessages` / `ConversationViewMapperTest` / 前端 `stream.test.ts`、`conversation.test.ts`、`App` 渲染测试）。
- `ReasoningBlock` 的具体 CSS 细节、无障碍标签及多轮思考时的折叠状态切换边界。
