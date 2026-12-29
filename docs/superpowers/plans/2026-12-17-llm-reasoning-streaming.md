# LLM 思考过程（Reasoning）实时流式返回与历史展示 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 将大模型输出中的思考过程（`ReasoningPart`）通过 SSE 实时推送到前端展示，并脱敏落库到公开对话历史中以支持刷新和历史回看。

**Architecture:** 后端新增 `AgentEventType.REASONING_DELTA` 事件，在 `ModelStreamCaller` 消费流式 `ReasoningPart` 并实时推送（非工作流轮次），同时在 `RunState` 缓存部分思考内容以支持中断保留；公开历史落库时剥离供应商 `OpaquePayload` 和内部属性仅保存纯文本 `ReasoningPart`，由 `ConversationViewMapper` 映射为 `kind: "reasoning"` 分片；前端在 `stream.ts` / `conversation.ts` 接入该事件并新增可折叠的 `ReasoningBlock` 组件。

**Tech Stack:** Java 17, Spring Boot 4.2, Spring AI 2.1.0, JUnit 5, React 18, TypeScript, Vitest, Testing Library.

**Spec:** [2026-12-17-llm-reasoning-streaming-design.md](../specs/2026-12-17-llm-reasoning-streaming-design.md)

## Global Constraints

- 禁止防御性编程；直白清楚表达业务目的和逻辑。
- 禁止使用 `var` 声明 Java 变量。
- 禁止内部类（Builder 除外），生产代码与测试代码均遵守。
- 纯数据模型放 `model` module，持久化相关放 `persistence` module，运行时放 `runtime` module，应用接入放 `app` module。
- 不修改数据库表结构；复用 `chat_message.message_payload_json` 与 `CheckpointJsonCodec`。
- 兼容 Spring AI 2.1 `StreamingParts` 增量过滤（`partIndex == null || isPartial`）和旧版 `metadata.isThought = true`。
- 思考内容不得混入 `TEXT_DELTA`、`AssistantMessage.getText()` 或前端「复制回复」。

## Review Focus

1. OpenAI Responses API 流尾发送 `StreamingParts.complete(ReasoningPart)` 时不能重复推送思考增量（由 Task 1 测试钉死）。
2. `ReasoningPart` 的 `text()` 为 null/空而 `summary()` 非空时（Responses API 推理摘要），流式推送和历史落库均须取 `summary()`（由 Task 1 与 Task 2 测试钉死）。
3. 流式阶段仅收到思考分片（尚未收到正文）即发生上游异常时，`RunState.partialAssistantMessage()` 仍须返回包含 `ReasoningPart` 的消息并落库，且 `getText()` 为空（由 Task 1 测试钉死）。
4. `ReasoningPart` 携带供应商 `OpaquePayload` 或 `attributes` 时，公开历史落库必须剥离这些字段，只保留纯文本（由 Task 2 测试钉死）。
5. 前端回复同时包含 `reasoning` 与 `text` 分片时，点击「复制」按钮必须只复制 `text` 内容，不包含思考过程（由 Task 4 测试钉死）。

---

### Task 1: Backend Event Model & Runtime Reasoning Streaming

**Files:**
- Modify: `backend/model/src/main/java/com/dataagent/model/agent/AgentEventType.java`
- Modify: `backend/model/src/main/java/com/dataagent/model/agent/AgentEvent.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/agent/RunEventPublisher.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/agent/RunState.java`
- Modify: `backend/runtime/src/main/java/com/dataagent/runtime/agent/ModelStreamCaller.java`
- Test: `backend/runtime/src/test/java/com/dataagent/runtime/agent/ChatRuntimeTest.java`

**Interfaces:**
- Consumes: Spring AI `ReasoningPart`, `TextPart`, `StreamingParts`
- Produces:
  - `AgentEventType.REASONING_DELTA`
  - `AgentEvent.reasoningDelta(String sessionId, int modelIteration, String text)`
  - `RunEventPublisher.reasoningDelta(int modelIteration, String text)`
  - `RunState.appendPartialReasoning(String text)` & updated `RunState.partialAssistantMessage()`

- [ ] **Step 1: Write failing tests in `ChatRuntimeTest.java`**

Add tests to `backend/runtime/src/test/java/com/dataagent/runtime/agent/ChatRuntimeTest.java`:
1. `streamsReasoningDeltasFromTextSummaryAndLegacyThought`:
   - Stream chunks: `StreamingParts.partial(ReasoningPart.of("第一步"), 0)`, `StreamingParts.partial(new ReasoningPart(null, "摘要", null, Map.of()), 0)`, `StreamingParts.complete(ReasoningPart.of("第一步摘要"), 0)` (must be ignored), legacy `AssistantMessage` with `isThought=true` and content `"旧思考"`, and `AssistantMessage("最终回答")`.
   - Assert `REASONING_DELTA` texts equal `List.of("第一步", "摘要", "旧思考")`.
   - Assert `TEXT_DELTA` texts equal `List.of("最终回答")`.
   - Assert `store.answer.getText()` equals `"最终回答"`.
2. Update `streamFailurePersistsOnlyVisibleText` (or add `streamFailurePersistsPartialReasoningAndText` + `streamFailureWithOnlyReasoningPersistsPartialReasoning`):
   - When reasoning `"思考"` + text `"部分答案"` arrives then `Flux.error(...)`: assert `REASONING_DELTA` has `List.of("思考")`, `TEXT_DELTA` has `List.of("部分答案")`, `store.answer.getText()` is `"部分答案"`, and `store.answer.getParts()` contains a `ReasoningPart` with text `"思考"`.
   - When only reasoning `"仅思考"` arrives then `Flux.error(...)`: assert `store.answer` is non-null, `store.answer.getText()` is `""`, and `store.answer.getParts()` contains `ReasoningPart` with text `"仅思考"`.
3. `suppressesReasoningInsideWorkflowNodes`:
   - When `runState.inWorkflow()` is true during a workflow node call emitting `ReasoningPart.of("内部思考")`, assert no `REASONING_DELTA` event is published.

- [ ] **Step 2: Run test to verify it fails**

Run: `.\mvnw.cmd -pl backend/runtime test -Dtest=ChatRuntimeTest`
Expected: FAIL (compile error: `REASONING_DELTA` not found).

- [ ] **Step 3: Implement event model & runtime streaming**

1. `AgentEventType.java`: add `REASONING_DELTA` before `TEXT_DELTA`.
2. `AgentEvent.java`: add `public static AgentEvent reasoningDelta(String sessionId, int modelIteration, String text)`.
3. `RunEventPublisher.java`: add `void reasoningDelta(int modelIteration, String text)`.
4. `RunState.java`:
   - Add `private final StringBuffer partialReasoning = new StringBuffer();`
   - Add `void appendPartialReasoning(String text) { partialReasoning.append(text); }`
   - In `clearPartialText()`: also call `partialReasoning.setLength(0);`
   - In `partialAssistantMessage()`: if both `partialReasoning` and `partialText` are empty return `null`; otherwise build `List<MessagePart>` containing `ReasoningPart.of(partialReasoning.toString())` (when non-empty) and `TextPart.of(partialText.toString())` (when non-empty), and return `AssistantMessage.builder().parts(parts).build()`.
5. `ModelStreamCaller.java`:
   - In `call(...)`: compute `boolean publishReasoning = !runState.inWorkflow();`
   - Update `aggregateStream(Flux<ChatResponse> source, Consumer<String> onReasoningDelta, Consumer<String> onTextDelta)`:
     - On each chunk part where `StreamingParts.partIndex(part) == null || StreamingParts.isPartial(part)`:
       - If `part instanceof ReasoningPart reasoning`: resolve `String delta = StringUtils.hasLength(reasoning.text()) ? reasoning.text() : reasoning.summary();`, if `StringUtils.hasLength(delta)` call `onReasoningDelta.accept(delta)`.
       - If `part instanceof TextPart text && !text.text().isEmpty()`: call `onTextDelta.accept(text.text())`.
   - In `onReasoningDelta`: when `publishReasoning`, call `runState.appendPartialReasoning(reasoning)` and `runExecution.events().reasoningDelta(runState.modelIteration(), reasoning)`.

- [ ] **Step 4: Run tests to verify they pass**

Run: `.\mvnw.cmd -pl backend/model,backend/runtime test -Dtest=ChatRuntimeTest`
Expected: PASS.

- [ ] **Step 5: Commit**

```powershell
git add backend/model/src/main/java/com/dataagent/model/agent/AgentEventType.java backend/model/src/main/java/com/dataagent/model/agent/AgentEvent.java backend/runtime/src/main/java/com/dataagent/runtime/agent/RunEventPublisher.java backend/runtime/src/main/java/com/dataagent/runtime/agent/RunState.java backend/runtime/src/main/java/com/dataagent/runtime/agent/ModelStreamCaller.java backend/runtime/src/test/java/com/dataagent/runtime/agent/ChatRuntimeTest.java
git commit -m "feat(runtime): stream ReasoningPart deltas via REASONING_DELTA events"
```

---

### Task 2: Public History Persistence & View Mapping

**Files:**
- Modify: `backend/persistence/src/main/java/com/dataagent/persistence/service/HistoryMessages.java`
- Modify: `backend/app/src/main/java/com/dataagent/app/PostgresConversationStore.java`
- Modify: `backend/app/src/main/java/com/dataagent/app/api/ConversationViewMapper.java`
- Test: `backend/app/src/test/java/com/dataagent/app/api/ConversationViewMapperTest.java`
- Test: `backend/app/src/test/java/com/dataagent/app/api/ChatApiNamingContractTest.java`

**Interfaces:**
- Consumes: `AgentEventType.REASONING_DELTA`, `AgentEvent.reasoningDelta(...)` from Task 1
- Produces:
  - `HistoryMessages.restoreAssistant(int messageSequence, int modelIteration, List<String> reasoningTexts, String text, List<AssistantMessage.ToolCall> calls, boolean partial)`
  - `ConversationViewMapper.from(...)` JSON part `{ "kind": "reasoning", "iteration": <int>, "text": "<string>", "tool": null, "state": null }`

- [ ] **Step 1: Write failing tests in `ConversationViewMapperTest.java` and `ChatApiNamingContractTest.java`**

1. In `ChatApiNamingContractTest.java`, add `reasoningDeltaKeepsWireContract()`:
   - Serialize `AgentEvent.reasoningDelta("s1", 2, "先核对口径")`.
   - Assert `type` is `"REASONING_DELTA"`, `sessionId` is `"s1"`, `iteration` is `2`, `text` is `"先核对口径"`, `tool` is `null`, `status` is `null`.
2. In `ConversationViewMapperTest.java`, add:
   - `mapsReasoningPartBeforeTextAndToolAndStripsOpaqueMetadata`:
     - Construct `AssistantMessage` via `HistoryMessages.restoreAssistant(1, 1, List.of("分析指标口径"), "最终回答", List.of(call), false)`.
     - Verify restored `ReasoningPart` has `payload() == null` and `attributes().isEmpty()`.
     - Run `ConversationViewMapper.from(snapshot)` and assert `parts[0]` has `kind = "reasoning"`, `iteration = 1`, `text = "分析指标口径"`, `tool = null`, `state = null`; `parts[1]` has `kind = "text"`; `parts[2]` has `kind = "tool"`.
   - `mapsSummaryReasoningPartWhenTextIsNull`:
     - Construct `AssistantMessage` with `new ReasoningPart(null, "推理摘要", new OpaquePayload("openai", "encrypted", "secret"), Map.of("k", "v"))`, extract public reasoning texts and verify `ConversationViewMapper` maps `kind = "reasoning"`, `text = "推理摘要"`.

- [ ] **Step 2: Run tests to verify they fail**

Run: `.\mvnw.cmd -pl backend/app test -Dtest=ConversationViewMapperTest,ChatApiNamingContractTest`
Expected: FAIL (compile error: 6-arg `restoreAssistant` not found).

- [ ] **Step 3: Implement `HistoryMessages`, `PostgresConversationStore`, and `ConversationViewMapper`**

1. `HistoryMessages.java`:
   - Keep 5-arg `restoreAssistant(messageSequence, modelIteration, text, calls, partial)` delegating to 6-arg with `List.of()`.
   - Implement 6-arg `restoreAssistant(int messageSequence, int modelIteration, List<String> reasoningTexts, String text, List<AssistantMessage.ToolCall> calls, boolean partial)`:
     - Build `List<MessagePart> parts = new ArrayList<>();`
     - For each non-empty string in `reasoningTexts`, add `ReasoningPart.of(reasoning)` (null payload, empty attributes).
     - If `text != null && !text.isEmpty()`, add `TextPart.of(text)`.
     - For each `AssistantMessage.ToolCall call : calls`, add `ToolCallPart.of(call)`.
     - Return `AssistantMessage.builder().parts(parts).properties(Map.of(MESSAGE_SEQUENCE, messageSequence, MODEL_ITERATION, modelIteration, PARTIAL_CONTENT, partial)).build()`.
2. `PostgresConversationStore.java`:
   - In `appendAssistantMessage(...)`: extract public reasoning texts from `message.getParts()` (for each `ReasoningPart`, take `text()` if non-empty else `summary()`; keep non-empty values) and pass to `HistoryMessages.restoreAssistant(...)`.
3. `ConversationViewMapper.java`:
   - Inside `else if (message instanceof AssistantMessage assistant)`: before the `if (!assistant.getText().isEmpty())` block, extract non-empty reasoning text from `assistant.getParts()` (for each `ReasoningPart`, take `text()` if non-empty else `summary()`), join with `""`, and if non-empty add `parts.addObject().put("kind", "reasoning").put("iteration", modelIteration).put("text", reasoningText).putNull("tool").putNull("state")`.

- [ ] **Step 4: Run tests to verify they pass**

Run: `.\mvnw.cmd -pl backend/persistence,backend/app test -Dtest=ConversationViewMapperTest,ChatApiNamingContractTest`
Expected: PASS.

- [ ] **Step 5: Commit**

```powershell
git add backend/persistence/src/main/java/com/dataagent/persistence/service/HistoryMessages.java backend/app/src/main/java/com/dataagent/app/PostgresConversationStore.java backend/app/src/main/java/com/dataagent/app/api/ConversationViewMapper.java backend/app/src/test/java/com/dataagent/app/api/ConversationViewMapperTest.java backend/app/src/test/java/com/dataagent/app/api/ChatApiNamingContractTest.java
git commit -m "feat(history): persist sanitized ReasoningPart and map to reasoning view part"
```

---

### Task 3: Frontend SSE Stream Parsing & Conversation State

**Files:**
- Modify: `frontend/src/types.ts`
- Modify: `frontend/src/stream.ts`
- Modify: `frontend/src/conversation.ts`
- Test: `frontend/src/stream.test.ts`
- Test: `frontend/src/conversation.test.ts`

**Interfaces:**
- Consumes: SSE event `REASONING_DELTA` and history part `{ kind: 'reasoning', iteration, text }` from Tasks 1-2
- Produces:
  - `AgentEvent['type']` including `'REASONING_DELTA'`
  - `MessagePart` union including `{ kind: 'reasoning'; iteration: number; text: string }`
  - `AssistantMessage['phase']` including `'reasoning'`
  - `applyAgentEvent` handling `'REASONING_DELTA'`

- [ ] **Step 1: Write failing tests in `stream.test.ts` and `conversation.test.ts`**

1. In `frontend/src/stream.test.ts`:
   - Add test `reads reasoning delta events`: stream `REASONING_DELTA` with text `"先思考"` followed by `COMPLETED`; assert `events.map(e => e.type)` equals `['REASONING_DELTA', 'COMPLETED']` and `events[0].text` is `'先思考'`.
2. In `frontend/src/conversation.test.ts`:
   - Add test `accumulates reasoning deltas per iteration and preserves reasoning on completion`:
     - Apply `MODEL_STARTED` (iter 1), two `REASONING_DELTA` (`"第一步"`, `"第二步"`), `TEXT_DELTA` (`"结论"`), `MODEL_COMPLETED` (`"结论"`), `COMPLETED` (`"结论"`).
     - Assert after first `REASONING_DELTA` `phase` is `'reasoning'`; after `TEXT_DELTA` `phase` is `'model'`; final `parts` equals `[{ kind: 'reasoning', iteration: 1, text: '第一步第二步' }, { kind: 'text', iteration: 1, text: '结论' }]`.
   - Add test `keeps reasoning parts separated across iterations`:
     - Apply `REASONING_DELTA` iter 1, `TOOL_STARTED` iter 1, `REASONING_DELTA` iter 2, `TEXT_DELTA` iter 2.
     - Assert `parts.map(p => [p.kind, p.iteration])` equals `[['reasoning', 1], ['tool', 1], ['reasoning', 2], ['text', 2]]`.

- [ ] **Step 2: Run tests to verify they fail**

Run: `npm --prefix frontend test -- src/stream.test.ts src/conversation.test.ts`
Expected: FAIL.

- [ ] **Step 3: Implement `types.ts`, `stream.ts`, and `conversation.ts`**

1. `frontend/src/types.ts`:
   - Add `'REASONING_DELTA'` to `AgentEvent['type']`.
   - Add `| { kind: 'reasoning'; iteration: number; text: string }` to `MessagePart`.
   - Add `'reasoning'` to `AssistantMessage['phase']`.
2. `frontend/src/stream.ts`:
   - Add `'REASONING_DELTA'` to `eventTypes`.
3. `frontend/src/conversation.ts`:
   - Add `setRoundReasoning(parts: MessagePart[], iteration: number, text: string): MessagePart[]` mirroring `setRoundText` (append mode).
   - In `applyAgentEvent`:
     - `case 'REASONING_DELTA': return { ...message, phase: 'reasoning', parts: setRoundReasoning(message.parts, event.iteration, event.text ?? '') };`
     - `case 'TEXT_DELTA': return { ...message, phase: 'model', parts: setRoundText(message.parts, event.iteration, event.text ?? '', true) };`

- [ ] **Step 4: Run tests to verify they pass**

Run: `npm --prefix frontend test -- src/stream.test.ts src/conversation.test.ts`
Expected: PASS.

- [ ] **Step 5: Commit**

```powershell
git add frontend/src/types.ts frontend/src/stream.ts frontend/src/conversation.ts frontend/src/stream.test.ts frontend/src/conversation.test.ts
git commit -m "feat(frontend): parse REASONING_DELTA events and store reasoning message parts"
```

---

### Task 4: Frontend `ReasoningBlock` UI, Styles & End-to-End Rendering Tests

**Files:**
- Create: `frontend/src/ReasoningBlock.tsx`
- Modify: `frontend/src/App.tsx`
- Modify: `frontend/src/styles.css`
- Test: `frontend/src/App.reasoning.test.tsx`

**Interfaces:**
- Consumes: `MessagePart` (`kind: 'reasoning'`), `AssistantMessage['phase']` (`'reasoning'`) from Task 3
- Produces: `ReasoningBlock({ part, active }: { part: Extract<MessagePart, { kind: 'reasoning' }>; active: boolean })`

- [ ] **Step 1: Write failing tests in `frontend/src/App.reasoning.test.tsx`**

Test cases (using Testing Library + mocked `apiFetch` / `apiJson` matching `App.plan.test.tsx` pattern):
1. `expands reasoning while streaming and auto-collapses when text arrives or stream completes`:
   - Stream `MODEL_STARTED`, `REASONING_DELTA` (`"正在分析数据"`), pause before `TEXT_DELTA`, assert `<details>` is open and shows `"正在思考"` and `"正在分析数据"`.
   - Enqueue `TEXT_DELTA` (`"最终答案"`) and `COMPLETED`, assert `<details>` auto-collapses (`open === false`) and summary shows `"思考过程"`.
2. `respects manual toggle during and after streaming`:
   - User clicks summary while streaming to close it; subsequent `REASONING_DELTA` does not force it back open.
3. `renders history reasoning collapsed by default and copies only final text`:
   - History snapshot contains `{ kind: 'reasoning', iteration: 1, text: '历史思考' }` and `{ kind: 'text', iteration: 1, text: '历史结论' }`.
   - Assert `<details>` is closed by default, opens on click, and clicking `"复制"` calls `navigator.clipboard.writeText('历史结论')` (excluding `'历史思考'`).

- [ ] **Step 2: Run test to verify it fails**

Run: `npm --prefix frontend test -- src/App.reasoning.test.tsx`
Expected: FAIL.

- [ ] **Step 3: Implement `ReasoningBlock.tsx`, wire into `App.tsx`, and add styles to `styles.css`**

1. Create `frontend/src/ReasoningBlock.tsx`:
   - Props: `{ part: Extract<MessagePart, { kind: 'reasoning' }>; active: boolean }`.
   - State: `const [manualOpen, setManualOpen] = useState<boolean | null>(null);`
   - `const open = manualOpen ?? active;`
   - Render `<details className={active ? 'reasoning-block reasoning-active' : 'reasoning-block'} open={open} onToggle={e => setManualOpen(e.currentTarget.open)}>` with `<summary>` (activity dot when `active`, label `active ? '正在思考' : '思考过程'`, chevron `<Icon name="chevron" className="tool-chevron" />`) and `<div className="reasoning-body">{part.text}</div>`.
   - Note: handle React `<details>` `onToggle` cleanly so programmatic `open` prop changes don't overwrite `manualOpen` (use `onClick` on `<summary>` with `e.preventDefault(); setManualOpen(!open);` so `manualOpen` only changes on explicit user interaction!).
2. Update `frontend/src/App.tsx`:
   - Import `ReasoningBlock`.
   - In `AssistantReply`:
     - Update `waitingLabel`: `message.phase === 'tool' ? '正在处理工具结果' : message.phase === 'reasoning' ? '正在思考' : message.phase === 'model' ? '正在生成回答' : '正在连接模型'`.
     - In `message.parts.map((part, index) => ...)`: render `<ReasoningBlock key={...} part={part} active={message.state === 'streaming' && index === message.parts.length - 1} />` when `part.kind === 'reasoning'`.
3. Update `frontend/src/styles.css`:
   - Add `.reasoning-block`, `.reasoning-block > summary`, `.reasoning-body` styles matching `.tool-call` palette (`#f4f3ee` background, `#dedfd5` border, muted text `#5c6652`, `white-space: pre-wrap`, `max-height: 300px; overflow: auto`).

- [ ] **Step 4: Run frontend and backend full verification**

Run: `npm --prefix frontend test`
Run: `npm --prefix frontend run build`
Run: `.\mvnw.cmd test`
Expected: All tests and builds PASS.

- [ ] **Step 5: Commit**

```powershell
git add frontend/src/ReasoningBlock.tsx frontend/src/App.tsx frontend/src/styles.css frontend/src/App.reasoning.test.tsx
git commit -m "feat(frontend): render collapsible ReasoningBlock for streaming and history reasoning"
```
