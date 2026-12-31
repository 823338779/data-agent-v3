# Agent 与 Workflow 快照链表化、纯净工具批次及工作流启动确认设计文档

## 1. 背景与意图

当前 [`AgentLoopState`](file:///home/antigravity/823338779/data-agent-v3/backend/model/src/main/java/com/dataagent/model/agent/AgentLoopState.java) 与 [`StartWorkflowTool`](file:///home/antigravity/823338779/data-agent-v3/backend/tool/src/main/java/com/dataagent/tool/workflow/StartWorkflowTool.java) 在状态建模和触发机制上存在以下问题：

1. **职责混载**：[`PendingToolBatch`](file:///home/antigravity/823338779/data-agent-v3/backend/model/src/main/java/com/dataagent/model/chat/PendingToolBatch.java) 额外携带了 `PendingBatchMode.AWAITING_WORKFLOW` 与 `fromWorkflowInstanceId`，[`AgentLoopState`](file:///home/antigravity/823338779/data-agent-v3/backend/model/src/main/java/com/dataagent/model/agent/AgentLoopState.java) 的 `inWorkflow()`、`activeWorkflowInstanceId()`、`bindWorkflowInstanceId(...)` 全部寄生在 `pendingToolBatch` 上，主状态自身并不持有正在运行的 [`WorkflowSnapshot`](file:///home/antigravity/823338779/data-agent-v3/backend/model/src/main/java/com/dataagent/model/workflow/WorkflowSnapshot.java)。
2. **快照结构未成链**：[`AcceptedRun`](file:///home/antigravity/823338779/data-agent-v3/backend/model/src/main/java/com/dataagent/model/agent/AcceptedRun.java) 在 `restoredChatState` 之外平行拆分了 `claimedWorkflow`，未能体现“主 Agent 快照指向活动 Workflow 快照、Workflow 快照指向暂停子 Agent 快照”的单向链表关系。
3. **跨轮持久化多余的迭代计数**：工作流子 Agent 快照持久化了上次执行的 ReAct 循环轮次 `iterations`（`AgentLoopState.loopIteration`），为此引入了 `copyState` 与 `copyChatState` 两套拷贝语义。
4. **缺少进入工作流前的用户确认门禁**：主 Agent 调用 `startWorkFlow` 时无需用户同意便直接创建并进入工作流实例，用户无法在工作流真正触发前审阅目标 `workflow` 与输入 `request` 或拦截调整。

本次重构的目标（**无需兼容已有旧存量数据**）：
- 将快照体系收敛为清晰的**单向链表**：`主 AgentLoopState ──(activeWorkflow)──► WorkflowSnapshot ──(pausedAgent)──► 子节点 AgentLoopState`；
- 让 [`PendingToolBatch`](file:///home/antigravity/823338779/data-agent-v3/backend/model/src/main/java/com/dataagent/model/chat/PendingToolBatch.java) 回归单一职责，仅记录当前 `AgentLoopState` 运行时尚未收尾的工具批次；
- 将 [`StartWorkflowTool`](file:///home/antigravity/823338779/data-agent-v3/backend/tool/src/main/java/com/dataagent/tool/workflow/StartWorkflowTool.java) 改造为与 `ask_user` 同类的**中断型工具**：调用时先挂起当前批次并向用户展示目标 `workflow` 与输入 `request`，待用户确认允许后才真正创建并进入工作流；若用户取消或提出修改意见，则不创建工作流实例，直接把反馈作为工具回执交回主 Agent；
- 快照中不再记录 `iterations` 等上次 ReAct 执行的循环计数，每次执行 ReAct 均在内存中从 `0` 开始重新计数。

---

## 2. 目标、非目标与反目标

### 目标
1. **快照链表化（内存对象引用 + 数据库外键指针）**：
   - [`AgentLoopState`](file:///home/antigravity/823338779/data-agent-v3/backend/model/src/main/java/com/dataagent/model/agent/AgentLoopState.java) 新增 `WorkflowSnapshot activeWorkflow` 字段作为链表指针；仅在用户确认允许进入工作流后才指向活动 [`WorkflowSnapshot`](file:///home/antigravity/823338779/data-agent-v3/backend/model/src/main/java/com/dataagent/model/workflow/WorkflowSnapshot.java)，并在节点推进、暂停恢复期间实时刷新，工作流结束或失效收口时置为 `null`。
   - `chat_checkpoint` 表通过显式可空外键列 `workflow_instance_id` 指向 `workflow_instance` 表，消除 `business_data` 闲置列并将 `pending_question` 列正名为 `pending_tool_batch`。
   - [`AcceptedRun`](file:///home/antigravity/823338779/data-agent-v3/backend/model/src/main/java/com/dataagent/model/agent/AcceptedRun.java) 收敛为 `(RunContext context, AgentLoopState restoredChatState)`，`restoredChatState` 即快照链表头节点。
2. **`PendingToolBatch` 纯净化**：
   - 删除 [`PendingBatchMode`](file:///home/antigravity/823338779/data-agent-v3/backend/model/src/main/java/com/dataagent/model/chat/PendingBatchMode.java) 枚举，删除 `PendingToolBatch` 上的 `fromWorkflowInstanceId`、`isWorkflowPause()`、`withWorkflowInstanceId(...)` 及未使用的 `withOriginSequence(...)`。
   - `PendingToolBatch` 仅保留 `(ToolBatchOrigin origin, List<ToolResultPart> completedReceipts, PendingQuestion pendingQuestion)`，纯粹表达当前层尚未完成回执写入的工具调用批次。
3. **`startWorkFlow` 启动前中断确认**：
   - `StartWorkflowTool.execute` 校验 `workflow` 与 `request` 后返回 [`AwaitUserInputResult`](file:///home/antigravity/823338779/data-agent-v3/backend/model/src/main/java/com/dataagent/model/tool/AwaitUserInputResult.java)，生成展示目标 `workflow` 与 `request` 的确认 [`PendingQuestion`](file:///home/antigravity/823338779/data-agent-v3/backend/model/src/main/java/com/dataagent/model/chat/PendingQuestion.java)（提供“确认启动工作流”与“取消启动”快捷操作按钮，同时允许自由文本输入修改意见）。
   - 用户点击“确认启动工作流”时：清空 `pendingToolBatch` 上的已答问题（保留未完成工具批次等待工作流最终结果），正式调用 `WorkflowRunner.start` 创建 `WorkflowSnapshot` 并挂接 `chatState.activeWorkflow`。
   - 用户点击“取消启动”或输入其他自由文本时：**不创建工作流实例**，直接将用户回复写入 `startWorkFlow` 工具回执并跳过同批尾部工具，交回主 `ReactAgent` 继续处理。
4. **移除快照中的 ReAct 迭代计数器**：
   - 删除 `AgentLoopState.loopIteration` 字段及 `WorkflowInstancePersistenceService` 快照 JSON 中的 `"iterations"` 键；
   - 每次执行 [`ReactAgent`](file:///home/antigravity/823338779/data-agent-v3/backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactAgent.java) 的推理循环时，均在方法局部变量中从 `0` 开始计数至 `MAX_MODEL_ITERATIONS`（100）；
   - 删除 `ConversationTranscript.copyChatState`，统一使用支持递归深拷贝完整快照链表的 `ConversationTranscript.copyState`。

### 非目标
- **不兼容存量快照数据**：Flyway 迁移直接清空存量 `chat_checkpoint` 并收口未终结 `workflow_instance`，不为旧版 JSON 字段保留兼容读取分支。
- 不改变 `StartWorkflowTool` 暴露给大模型的入参 JSON Schema（仍为 `workflow` 与 `request`）。
- 不支持工作流子节点嵌套启动子工作流（子节点 `ReactAgent.forNode` 继续排除 `startWorkFlow`，子节点 `AgentLoopState.activeWorkflow` 恒为 `null`）。
- 不移除 `chat_message` 历史消息表用于关联跨 Run 工具回执卡片的物理外键定位坐标 `ToolBatchOrigin(runId, assistantMessageSequence)`（详见 3. 约束）。

### 反目标
- 不得在用户未确认前提前插入 `workflow_instance` 记录或向前端推送 `WORKFLOW_NODE` 事件。
- 不得在 `PendingToolBatch` 中保留任何工作流实例 ID、工作流模式枚举或工作流判断逻辑。
- 不得在 `chat_checkpoint` 与 `workflow_instance` 两张表中双写两份 `WorkflowSnapshot` JSON 副本。
- 不得在任何快照（`chat_checkpoint` 或 `workflow_instance`）中持久化 ReAct 循环轮次计数。

---

## 3. 约束

1. **严格遵守仓库 `AGENTS.md` 编码规范**：
   - 禁止防御性编程，直白清楚表达业务目的和逻辑。
   - 禁止使用 `var` 声明 Java 变量。
   - 禁止内部类（Builder 除外），所有类型（含测试辅助类）必须为独立文件中的顶层类型。
   - 纯数据类归属 `model` 模块对应业务域包，数据库 Entity 保留在 `com.dataagent.persistence.entity`。
2. **MyBatis-Plus 可空列更新策略**：
   - [`ChatCheckpointEntity`](file:///home/antigravity/823338779/data-agent-v3/backend/persistence/src/main/java/com/dataagent/persistence/entity/ChatCheckpointEntity.java) 上的 `pendingToolBatchJson`（对应 `pending_tool_batch` 列）与 `workflowInstanceId`（对应 `workflow_instance_id` 列）均必须在 `@TableField` 上声明 `updateStrategy = FieldStrategy.ALWAYS`，确保会话原位 `updateById` 时可将非空旧值清空为 `NULL`。
3. **`chat_message` 历史表外键约束**：
   - `chat_message` 表存在生成列外键 `FOREIGN KEY (user_id, session_id, chat_request_position) REFERENCES chat_message(user_id, session_id, chat_message_position)`（其中 `chat_request_position = originRunId || ':' || assistantMessageSequence`），且 [`ConversationViewMapper`](file:///home/antigravity/823338779/data-agent-v3/backend/app/src/main/java/com/dataagent/app/api/ConversationViewMapper.java) 依赖该坐标将跨 Run 工具回执挂载回原助手工具卡片。因此 `PendingToolBatch` 保留不可变的 `ToolBatchOrigin` 仅用于定位原批次助手消息，不参与新一次 ReAct 执行的内存序列计数。

---

## 4. 方案对比与选型

1. **快照链表的内存与持久化（选定方案 A）**：
   - **方案 A（已选定）**：内存直接对象引用链表（`AgentLoopState.activeWorkflow -> WorkflowSnapshot -> pausedAgent.agentState`）+ 数据库显式外键指针列（`chat_checkpoint.workflow_instance_id -> workflow_instance.instance_id`）。表结构与对象模型一一对应，且 `WorkflowSnapshot` 仅存于 `workflow_instance` 一处，无双写失真风险。
   - **方案 B（未采纳）**：借用 `chat_checkpoint.business_data` JSON 存指针，缺少外键约束且保留 `pending_question` 旧列名。
   - **方案 C（未采纳）**：`chat_checkpoint` 单行全量嵌套序列化 `WorkflowSnapshot`，与 `workflow_instance` 双写冲突。
2. **`startWorkFlow` 启动前确认交互方式（选定中断工具复用 `PendingQuestion` 动作协议）**：
   - `StartWorkflowTool` 直接作为中断型工具返回 `AwaitUserInputResult(PendingQuestion)`，在工作流未启动前仅挂起主 `AgentLoopState.pendingToolBatch`（`activeWorkflow == null`）；复用现有 `PendingQuestion` 的 `kind` + `actions` 按钮渲染（主按钮“确认启动工作流”、次按钮“取消启动”）及开放自由文本回复能力，无需新增额外的 SSE 事件类型或确认专用接口。

---

## 5. 详细设计

### 5.1 快照链表拓扑与完整状态流转

```text
chat_checkpoint (主 AgentLoopState)
 ├── messages: List<Message>
 ├── stopCode: String (仅运行期内存使用，不落库)
 ├── pendingToolBatch: PendingToolBatch (仅记录主 Agent 当前挂起的工具批次：ask_user 待答、startWorkFlow 待确认、或 startWorkFlow 已确认等待工作流执行结果)
 └── activeWorkflow: WorkflowSnapshot   ──[DB: workflow_instance_id FK]──► workflow_instance (WorkflowSnapshot)
                                                                            ├── instanceId / instanceVersion
                                                                            ├── workflowName / definitionVersion
                                                                            ├── nodeId / nodeVisitId / variables
                                                                            ├── humanQuestion: PendingQuestion
                                                                            └── pausedAgent: PausedAgentNode
                                                                                 └── agentState: 子 AgentLoopState
                                                                                      ├── messages
                                                                                      ├── stopCode
                                                                                      ├── pendingToolBatch (子节点 ask_user 批次)
                                                                                      └── activeWorkflow (恒为 null)
```

端到端流转阶段：
1. **阶段 1：主 Agent 调用 `startWorkFlow`（挂起等待用户确认，未进入工作流）**
   - `StartWorkflowTool.execute` 校验 `workflow` 与 `request` 合法后，返回 `AwaitUserInputResult(confirmationQuestion)`；
   - `ToolBatchExecutor` 将批次写入 `chatState.pendingToolBatch`（含 `confirmationQuestion`），返回 `ReactRunResult.finished()`；
   - 此时 **`chatState.activeWorkflow == null`**，不创建 `workflow_instance` 记录；`chat_checkpoint` 仅保存 `pending_tool_batch`（`workflow_instance_id = NULL`），向前端展示目标工作流与 `request` 及确认/取消按钮。
2. **阶段 2A：用户拒绝或输入修改意见（不触发工作流）**
   - 下一轮 Run 恢复 `chatState`（`inWorkflow() == false`，`pendingToolBatch != null`）；
   - `ToolBatchExecutor.resumePausedBatch` 判定当前挂起调用为 `startWorkFlow` 且用户回复不是确认动作：不启动工作流，直接向 `startWorkFlow` 写入回执 `"用户未允许进入工作流，用户回复：" + userInput`，为同批尾部未执行工具补写跳过回执，清空 `pendingToolBatch = null`，立即进入主 `ReactAgent.reactLoop` 继续响应用户。
3. **阶段 2B：用户确认允许（正式创建并进入工作流链表）**
   - `ToolBatchExecutor.resumePausedBatch` 识别用户确认动作（`"确认启动工作流"`），从挂起的 `startWorkFlow` 调用参数解析出 `StartWorkflowResult(workflow, request)`，将 `chatState.pendingToolBatch` 切换为 `PendingToolBatch.awaitingToolResult(completedReceipts, origin)`（已消费确认问题，继续等待工作流最终执行回执），返回 `ReactRunResult.handoff(start)`；
   - `ChatRuntime` 调用 `WorkflowRunner.start(runExecution, chatState, start)`：创建初始 `WorkflowSnapshot`，第一时间执行 `chatState.setActiveWorkflow(snapshot)` 挂接链表，落库 `store.startWorkflow(...)` 并进入 `drive(...)`。
4. **阶段 3：工作流推进、内部暂停或完成**
   - **节点推进**：`store.advanceWorkflow(...)` 返回递增版本后的快照，同步刷新 `chatState.setActiveWorkflow(saved)`；
   - **节点暂停**（工作流人工审阅或子 Agent `ask_user`）：更新 `chatState.setActiveWorkflow(next)`；`finishCompleted` 事务内原子提交 `WAITING` 态 `workflow_instance`（同步更新 `state.setActiveWorkflow(saved)`）与 `chat_checkpoint`（`workflow_instance_id = saved.instanceId()`，`pending_tool_batch` 保持无问题的 `awaitingToolResult` 状态）；此时 `chatState.pendingQuestion()` 沿链表穿透返回 `activeWorkflow.pendingQuestion()`；
   - **工作流完成**：到达 `END` 提交 `COMPLETED` 后立即 `chatState.setActiveWorkflow(null)` 断开链表尾部；随后 `agent.resumeAfterWorkflow(...)` 回填 `startWorkFlow` 最终回执并清空 `chatState.pendingToolBatch = null`，交回主 Agent 生成总结（若主 Agent 总结时再次调用新的 `startWorkFlow`，自然回到阶段 1 再次请求用户确认）。
5. **跨轮恢复与失效收口（`PostgresConversationStore.begin`）**
   - 解码最新已完成 `ChatCheckpointEntity`；若 `workflow_instance_id != null`，加锁查询会话当前 `WAITING` 的 `WorkflowSnapshot`：
     - 匹配且 `waiting.pendingQuestion() != null`：挂接 `state.setActiveWorkflow(waiting)` 校验 `questionReply`，创建 `chat_run` 后 `claim` 为 `RUNNING` 并更新 `state.setActiveWorkflow(claimed)`；
     - 不匹配（如上轮工作流已 `COMPLETED` 或重启 `INTERRUPTED`，但主 Agent 未写入新 checkpoint）：执行 `closeExpiredWorkflowPause(state)`，截断 `startWorkFlow` 之后的同批调用，补写 `"工作流暂停点已失效，无法恢复"` 回执，清空 `pendingToolBatch = null` 与 `activeWorkflow = null`。

### 5.2 模型层与工具层改造（`model` & `tool` 模块）

1. **删除 [`PendingBatchMode`](file:///home/antigravity/823338779/data-agent-v3/backend/model/src/main/java/com/dataagent/model/chat/PendingBatchMode.java)**。
2. **精简 [`PendingToolBatch`](file:///home/antigravity/823338779/data-agent-v3/backend/model/src/main/java/com/dataagent/model/chat/PendingToolBatch.java)**：
   - 定义：`public record PendingToolBatch(ToolBatchOrigin origin, List<ToolResultPart> completedReceipts, PendingQuestion pendingQuestion)`（校验 `origin != null` 且 `completedReceipts = List.copyOf(completedReceipts)`）。
   - 工厂方法：
     - `PendingToolBatch.awaitingUserAnswer(PendingQuestion pendingQuestion, List<ToolResultPart> completedReceipts, ToolBatchOrigin origin)`：校验 `pendingQuestion != null`（适用于 `ask_user` 待答及 `startWorkFlow` 启动前待确认）；
     - `PendingToolBatch.awaitingToolResult(List<ToolResultPart> completedReceipts, ToolBatchOrigin origin)`：`pendingQuestion == null`（适用于 `startWorkFlow` 已获用户确认、正在等待工作流执行完成）。
   - `pausedToolCall(AssistantMessage batch)`：
     - 校验 `completedReceipts.size() < calls.size()` 且已完成前缀调用 ID 一一匹配；
     - 取 `paused = calls.get(completedReceipts.size())`；
     - 若 `pendingQuestion != null`，校验 `pendingQuestion.toolCallId().equals(paused.id())`；
     - 若 `pendingQuestion == null`，校验 `!"ask_user".equals(paused.name())`。
   - [`PendingQuestion.verifyAgainst`](file:///home/antigravity/823338779/data-agent-v3/backend/model/src/main/java/com/dataagent/model/chat/PendingQuestion.java)（若保留或删除未调用死代码）：不再硬编码限定 `"ask_user"`（检查未使用的 `verifyAgainst` 若无调用方可直接移除）。
3. **重构 [`AgentLoopState`](file:///home/antigravity/823338779/data-agent-v3/backend/model/src/main/java/com/dataagent/model/agent/AgentLoopState.java)**：
   - 字段：`messages`、`pendingToolBatch`、`WorkflowSnapshot activeWorkflow`、`stopCode`（移除 `loopIteration`）。
   - 方法：
     - `inWorkflow()`：`return activeWorkflow != null;`
     - `activeWorkflowInstanceId()`：`return activeWorkflow == null ? null : activeWorkflow.instanceId();`
     - `pendingQuestion()`：`return activeWorkflow != null ? activeWorkflow.pendingQuestion() : (pendingToolBatch == null ? null : pendingToolBatch.pendingQuestion());`
     - 删除 `bindWorkflowInstanceId(String)`。
4. **精简 [`AcceptedRun`](file:///home/antigravity/823338779/data-agent-v3/backend/model/src/main/java/com/dataagent/model/agent/AcceptedRun.java) 与 [`ChatTurnResult`](file:///home/antigravity/823338779/data-agent-v3/backend/model/src/main/java/com/dataagent/model/agent/ChatTurnResult.java)**：
   - `AcceptedRun(RunContext context, AgentLoopState restoredChatState)`；
   - `ChatTurnResult(WorkflowPauseCommit pauseCommit)`（提供 `completed()` 与 `awaitingWorkflow(WorkflowPauseCommit)`；当前待答问题统一从 `chatState.pendingQuestion()` 读取）。
5. **改造 [`StartWorkflowTool`](file:///home/antigravity/823338779/data-agent-v3/backend/tool/src/main/java/com/dataagent/tool/workflow/StartWorkflowTool.java)**：
   - 继承 `AbstractTool<StartWorkflowArguments, AwaitUserInputResult>`；
   - 定义常量：`QUESTION_KIND = "startWorkflow"`，`ACTION_CONFIRM = "confirmWorkflow"`，`ACTION_CANCEL = "cancelWorkflow"`，`CONFIRM_REPLY = "确认启动工作流"`；
   - `execute(StartWorkflowArguments input, ToolContext context)` 校验通过后构造确认 `PendingQuestion`：
     - `toolCallId`：`toolCallId(context)`
     - `questionText`：包含目标 `workflow` 名称（及已注册描述）与完整 `input.request()`，提示用户确认是否允许进入该工作流
     - `answerOptions`：`List.of()`
     - `questionKind`：`QUESTION_KIND`
     - `allowedActions`：`List.of(ACTION_CONFIRM, ACTION_CANCEL)`
   - 提供静态/实例辅助方法：
     - `public static boolean isConfirmed(String answerText)`：`return answerText != null && CONFIRM_REPLY.equals(answerText.strip());`
     - `public StartWorkflowResult resolveConfirmed(String arguments)`：解析并校验原 `ToolCall.arguments()`，返回 `new StartWorkflowResult(parsed.workflow(), parsed.request())`。

### 5.3 ReAct 循环轮次改为纯内存从 0 计数

1. **[`ReactAgent.reactLoop`](file:///home/antigravity/823338779/data-agent-v3/backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactAgent.java)**：方法内使用局部变量 `int iterations = 0;` 从 `0` 计数至 `MAX_MODEL_ITERATIONS`（100），不再读写 `AgentLoopState`。
2. **[`WorkflowInstancePersistenceService`](file:///home/antigravity/823338779/data-agent-v3/backend/persistence/src/main/java/com/dataagent/persistence/service/WorkflowInstancePersistenceService.java)**：`activeReact` JSON 仅保留 `{"agentName", "messages", "pendingBatch"}`，移除 `"iterations"`。
3. **[`ConversationTranscript`](file:///home/antigravity/823338779/data-agent-v3/backend/runtime/src/main/java/com/dataagent/runtime/helper/ConversationTranscript.java)**：删除 `copyChatState`，统一由 `copyState` 递归深拷贝 `messages`、`stopCode`、`pendingToolBatch` 与 `activeWorkflow` 整条链表。

### 5.4 数据库迁移与持久化层（`persistence` 模块）

1. **Flyway 迁移 `V39__checkpoint_workflow_link.sql`**：
   ```sql
   -- 无需兼容旧存量快照：清空旧主快照，同时将存量未终结工作流收口为 INTERRUPTED 以释放 workflow_one_open_per_session 唯一索引。
   DELETE FROM chat_checkpoint;

   UPDATE workflow_instance
   SET status = 'INTERRUPTED',
       version = version + 1
   WHERE status IN ('RUNNING', 'WAITING')
     AND NOT is_deleted;

   ALTER TABLE chat_checkpoint
       RENAME COLUMN pending_question TO pending_tool_batch;

   ALTER TABLE chat_checkpoint
       DROP COLUMN business_data,
       ADD COLUMN workflow_instance_id varchar(36),
       ADD FOREIGN KEY (user_id, session_id, workflow_instance_id)
           REFERENCES workflow_instance(user_id, session_id, instance_id);
   ```
2. **[`ChatCheckpointEntity`](file:///home/antigravity/823338779/data-agent-v3/backend/persistence/src/main/java/com/dataagent/persistence/entity/ChatCheckpointEntity.java)**：
   - `pendingToolBatchJson` 映射 `pending_tool_batch`（`FieldStrategy.ALWAYS`）；
   - `workflowInstanceId` 映射 `workflow_instance_id`（`FieldStrategy.ALWAYS`）；
   - 移除 `businessDataJson`。
3. **[`CheckpointJsonCodec`](file:///home/antigravity/823338779/data-agent-v3/backend/persistence/src/main/java/com/dataagent/persistence/service/CheckpointJsonCodec.java)**：
   - `encodePendingBatch` 输出 `{"originRunId", "originAssistantSequence", "completedPrefix"}` 及可选 `"question"`，移除 `"mode"` 与 `"fromWorkflowInstanceId"`。
4. **[`ChatCheckpointPersistenceService`](file:///home/antigravity/823338779/data-agent-v3/backend/persistence/src/main/java/com/dataagent/persistence/service/ChatCheckpointPersistenceService.java)** 与 **[`WorkflowInstancePersistenceService`](file:///home/antigravity/823338779/data-agent-v3/backend/persistence/src/main/java/com/dataagent/persistence/service/WorkflowInstancePersistenceService.java)**：
   - `checkpoints.put(...)` 持久化 `state.activeWorkflowInstanceId()`；
   - `workflowStore.finish(...)` 返回递增版本后的 `WorkflowSnapshot` 供 `finishCompleted` 刷新 `state.setActiveWorkflow(saved)`。

### 5.5 运行时、会话存储与前端交互（`runtime`、`app` & `frontend`）

1. **[`ToolBatchExecutor`](file:///home/antigravity/823338779/data-agent-v3/backend/runtime/src/main/java/com/dataagent/runtime/toolexecutor/ToolBatchExecutor.java) 与 [`ReactAgent`](file:///home/antigravity/823338779/data-agent-v3/backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactAgent.java)**：
   - `executeCalls` 中所有中断型工具（`ask_user`、`startWorkFlow`）统一走 `AwaitUserInputResult` 分支，写入 `PendingToolBatch.awaitingUserAnswer(...)` 并结束本轮循环；
   - `ReactAgent.run` 在 `state.getPendingToolBatch() != null` 时调用 `batches.resumePausedBatch(answerText)`：
     - 若挂起调用为 `startWorkFlow` 且 `StartWorkflowTool.isConfirmed(answerText)`：调用 `StartWorkflowTool.resolveConfirmed(pausedCall.arguments())` 解析 `StartWorkflowResult`，将 `state.pendingToolBatch` 更新为 `PendingToolBatch.awaitingToolResult(pending.completedReceipts(), pending.origin())`，直接返回 `ReactRunResult.handoff(start)`（不进入主模型 `reactLoop`）；
     - 若挂起调用为 `startWorkFlow` 但未确认（取消或自由文本反馈）：以 `"用户未允许进入工作流，用户回复：" + answerText` 作为回执调用 `finishPausedBatch(...)`，随后进入主模型 `reactLoop`；
     - 若挂起调用为 `ask_user`：以 `answerText` 作为回执调用 `finishPausedBatch(...)`，随后进入 `reactLoop`。
2. **[`ChatRuntime`](file:///home/antigravity/823338779/data-agent-v3/backend/runtime/src/main/java/com/dataagent/runtime/agent/ChatRuntime.java) 与 [`WorkflowRunner`](file:///home/antigravity/823338779/data-agent-v3/backend/runtime/src/main/java/com/dataagent/runtime/workflow/WorkflowRunner.java)**：
   - `ChatRuntime.executeTurn` 消除 `while (true)` 循环，按直线流程调度：
     - 若 `chatState.inWorkflow()`：执行 `workflows.resume(runExecution, chatState, userInput)`；
     - 否则：执行 `runMainAgent(...)`，若返回 `isWorkflowHandoff()`（即用户本轮刚确认了 `startWorkFlow`），接着执行 `workflows.start(runExecution, chatState, outcome.workflowHandoff())`；
     - 工作流若暂停返回 `ChatTurnResult.awaitingWorkflow(pauseCommit)`，若完成则调用 `agent.resumeAfterWorkflow(...)` 生成总结（若总结中再次调用 `startWorkFlow`，已在 `AwaitUserInputResult` 处挂起等待下一轮确认，直接返回 `ChatTurnResult.completed()`）。
3. **前端确认按钮适配（`frontend`）**：
   - [`types.ts`](file:///home/antigravity/823338779/data-agent-v3/frontend/src/types.ts)：`PendingQuestion.kind` 增加 `'startWorkflow'`，`WorkflowAction` 增加 `'confirmWorkflow' | 'cancelWorkflow'`；
   - [`App.tsx`](file:///home/antigravity/823338779/data-agent-v3/frontend/src/App.tsx)：`actionLabels` 增加 `confirmWorkflow: '确认启动工作流'`、`cancelWorkflow: '取消启动'`，并为 `confirmWorkflow` 设置 `variant="primary"` 主按钮样式；`ToolCall` 在 `tool.name === 'startWorkFlow' && state === 'pending'` 且未产生工作流节点时同样友好展示等待状态。

---

## 6. 留给实现阶段的细节

- 主 Agent 系统提示词（[`ChatConfiguration`](file:///home/antigravity/823338779/data-agent-v3/backend/app/src/main/java/com/dataagent/app/config/ChatConfiguration.java)）与 `StartWorkflowTool` 工具描述措辞微调（说明调用 `startWorkFlow` 会先向用户展示目标工作流与请求内容并等待确认）。
- 各模块测试更新：
  - `model` & `tool`：`PendingToolBatchTest`、`WorkflowSnapshotTest`、`ToolSchemaContractTest`（覆盖 `StartWorkflowTool` 返回确认 `PendingQuestion` 及确认/拒绝判定）；
  - `persistence`：`PendingToolBatchCodecTest`、`ChatCheckpointPersistenceContractTest`；
  - `runtime` & `app`：`ChatRuntimeTest`、`ExplorationWorkflowsTest`、`DbtModelingWorkflowTest`、`PersistenceNamingIntegrationTest` 适配“调用 `startWorkFlow` -> 确认启动 -> 执行工作流”两步流转，并新增“用户拒绝/自由文本修改 `startWorkFlow` 时不创建工作流实例、直接回退主 Agent”的回归测试；
  - `frontend`：补充 `startWorkflow` 确认/取消按钮渲染与点击发送单测。
