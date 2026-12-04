# Agent 完整状态 Checkpoint 设计

日期为 2026-12-04。状态为待用户确认，已完成独立的实现可行性审阅。

## 已确定的目标

参考 Spring AI Alibaba 2.1.0.1 的 checkpoint 状态模型和存储职责，将当前运行时的 checkpoint 改为完整 Agent 状态快照。运行控制使用现有 ReAct 模型与工具循环。

用户已经确定以下行为。

- 一次 Agent 调用成功产生最终回答后保存一份 checkpoint。
- 一次调用内部可以多次调用模型和工具。中途失败、取消、重启中断或达到迭代上限时，checkpoint 保持在上一次成功调用的状态。
- 新调用读取最新 checkpoint，恢复状态，再合并当前输入。
- 采用完整状态快照方案，消息和业务状态统一序列化到 checkpoint 的 `state_data`。

成功标准是同一会话跨调用、跨进程重启后恢复相同的消息及业务状态。成功回答与对应快照在数据库里一起提交。失败调用的执行记录可通过历史查询查看，后续模型输入由已提交的 checkpoint 和当前输入构成。

## 方案取舍

| 方案 | 收益 | 成本 | 决定 |
| --- | --- | --- | --- |
| 完整状态快照 | Checkpoint 自包含，保存和恢复路径直接，符合 Alibaba 的 `checkpoint.state` 语义 | 每个成功调用保存当时完整的工作窗口 | 用户已选择 |
| 业务状态加消息区间引用 | 复用当前 `chat_model_message` | 恢复依赖消息区间查询，状态被拆成多处 | 本次采用上一方案 |

设计范围涵盖状态导出与还原、checkpoint 存储、调用完成事务、历史数据兼容以及相关测试。Graph 调度、节点位置、调用中途续跑、历史分支、人工审批和大对象外置属于后续独立需求。当前聊天 API 继续以 `sessionId` 和用户提问发起一次新调用。

## 与 Alibaba 的对应关系

| Alibaba 职责 | 本项目实现 |
| --- | --- |
| `Checkpoint.state` | 当前 Agent 的全部可持久化工作状态 |
| `BaseCheckpointSaver` 读写状态快照 | 独立 `CheckpointSaver` 契约，由持久化模块实现 |
| `threadId` 选择会话快照 | 使用已有 `sessionId` |
| checkpoint 标识和最新记录排序 | 使用已有自增 `checkpoint_id` |
| 新调用恢复状态后归并输入 | 还原 `OverAllState`，按现有策略追加当前 UserMessage |
| 运行时决定保存边界 | `ReactAgent` 最终回答成功分支触发完成事务 |

上游源码依据见 [调研记录](/E:/IdeaProjects/agent-root/runtime-impl/docs/alibaba-agent-checkpoint.md)。上游会在图节点边界保存，本设计的保存边界由用户指定为完整调用结束。

## 状态模型

`Checkpoint` 是独立的数据对象，包含 `checkpointId`、`sessionId`、`runId`、`state`、`createdAt`。`state` 在逻辑上是一个 `Map<String, Object>`，`messages` 是保留键，其他键来自当前 `OverAllState.values`。数据库关联信息放在 Checkpoint 字段中。

`OverAllState` 继续提供 `messages()`、`value()` 和现有消息归并语义，增加完整状态导出及还原能力。恢复后，各个业务状态键在首个 Hook 执行前可读。消息按照 `messageId` 原位更新或追加，摘要继续使用 `ReplaceAllWith` 替换工作窗口。

最终回答先写入内存中的工作状态，再导出整份状态交给完成事务。导出的 `messages` 包含最终回答一次。Hook 的业务状态、摘要标记、消息 parts、消息顺序和元数据均属于快照内容。只读快照及下一次调用使用各自的消息和集合副本，避免后续内存修改影响已保存状态。

`RunnableConfig.metadata`、`RunnableConfig.context`、工具客户端、模型对象以及流式输出缓冲区具有本次调用的生命周期。它们在调用时创建。`modelIteration` 已被现有 Hook 当作状态读取，因此随状态导出保存，下一次调用从迭代 1 开始，在第一个 Hook 执行前覆盖它。`runId` 和运行内消息序号也由新调用重新建立。

### 序列化边界

消息编码继续使用现有 `SessionEventCodec`。其他状态使用 JSON 数据类型，包含字符串、布尔值、数值、空值、列表及字符串键对象。现有的整数 Hook 状态须保持 `Integer` 读取行为。JSON 对象和数组恢复为 Map 和 List。自定义 Java 实例进入持久化状态前由业务转为上述数据表示。

这是设计者选择的首版类型契约，依据是当前已有持久化编码和 Hook 用法。实现者需明确数值的规范化规则，覆盖 Integer、Long 范围及浮点值，避免静默溢出。消息自己的 parts 和 metadata 使用原有消息编解码契约。

新 `state_data` 使用显式版本化对象，其结构为 `format = agent-state-v1` 与 `state`。`state.messages` 存放编码后的消息数组，其余条目保存业务状态。`format` 与业务状态属于不同层，避免和业务键冲突。读取时按数据格式分派到新格式或旧格式解析。编码或解码失败向调用方抛出原始存储异常，由既有调用失败流程处理。

### 系统指令

作为最小范围的工程选择，沿用当前消息窗口的系统指令语义。新会话先建立系统消息，再追加当前提问。已有快照中的系统消息随状态恢复。`RunStartContext` 携带恢复的状态及既有的来源标记，供 Agent 判断初始化系统消息的时机。旧历史恢复中来源标记的行为按照下面的兼容规则处理。

## 存储职责与接口边界

`CheckpointSaver` 放在 `agent-runtime` 的 persistence 包，依赖 model 模块中的 Checkpoint 数据对象。持久化模块通过现有 checkpoint Service、Mapper 和 Entity 实现该契约。复用现有类完成实现，避免再包装一层只有转发作用的 Service。

首版契约包含两个操作。

- `getLatest(sessionId)` 读取该会话最新存储的 Checkpoint。
- `put(sessionId, runId, state)` 插入完整快照并返回带数据库标识的 Checkpoint。

`getLatest` 对数据库记录解码，返回该记录实际代表的状态。旧格式的历史补齐由调用入口的兼容恢复处理承担。它产生本次调用的初始状态，数据库中的旧 Checkpoint 标识仍对应原来的快照。

现有 `Saver` 继续负责会话、原始历史和 Run 生命周期。将 `finishCompleted` 的 `modelInput` 参数换成最终完整状态。最终回答参数继续用于写入原始历史。`PostgresSaver` 在完成事务内调用 `CheckpointSaver.put`。当前 `saveCheckPoint(startMessageId, endMessageId)` 的调用者迁移到完整快照契约，原消息区间接口随之退出运行时。

`RunStartContext` 从仅携带 `List<Message>` 改为携带完整的恢复状态。具体使用 Map 或专用状态载体由实现者选择，应遵守 model 模块对 agent-runtime 的依赖方向。`OverAllState` 的运行时实现位于 agent-runtime，model 数据对象使用可序列化的数据结构。

## 一次调用的流程

### 开始调用

1. `PostgresSaver.begin` 在现有事务中创建或锁定会话，检查当前活动 Run。
2. 读取最新 checkpoint。新格式直接解码为完整状态。旧数据按兼容规则构造初始状态。
3. 创建新的 Run，保存本次用户提问，返回 `RunStartContext`。
4. Agent 还原 `OverAllState`，按既有系统指令规则初始化消息，再通过已有状态归并策略追加本次 UserMessage。
5. 进入现有模型与工具循环，模型调用次数从 1 开始。

全新会话返回空状态。新格式 checkpoint 之后的历史记录属于执行记录，正常状态恢复使用快照中的数据。

### 成功完成

最终回复必须通过已有完整性校验，并且没有待执行的工具调用。Agent 将它归并到工作状态后调用 `finishCompleted`。持久化事务依次完成以下动作。

1. 锁定仍处于 RUNNING 的 Run。
2. 将最终回答写入原始历史。
3. 序列化最终工作状态并追加一份 checkpoint。
4. 将 Run 更新为 COMPLETED，更新会话活动时间。

事务成功后，Agent 发布完成事件。序列化、写入和终态提交发生在同一个事务边界中。任一动作失败时全部回滚，已有 checkpoint 保持可用。失败收尾再通过既有 `finishIncomplete` 流程保存失败状态。

数据库 Run 写锁和状态转换约束成功调用的提交次数。事务回滚后，同一活动 Run 的完成提交可以重试。已完成 Run 的再次完成提交沿用既有的非法状态行为。同一会话保持单活动 Run，模型和工具执行期间使用现有的短事务写入方式。

### 失败、取消与重启

失败、取消、迭代耗尽和冷启动中断继续记录 Run 终态及可展示的历史内容。下一次提问从最近成功调用的快照建立状态。例子为 A 成功、B 中断、C 新提问时，C 的上下文来自 A 的快照及 C 的提问。

已完成工具操作的外部结果可能存在，历史中保存其回执。后续模型的工作状态严格依据成功提交的 checkpoint。这个行为是本次恢复语义的直接结果，应通过失败后续问测试明确体现。

## 表结构演进

复用 `chat_checkpoint` 的 `checkpoint_id`、`session_id`、`run_id`、`state_data` 和 `created_at`。最新记录按 `checkpoint_id DESC LIMIT 1` 读取，沿用现有会话外键和清理行为。完整状态位于一条 `state_data` 记录中。

新增后续 Flyway 迁移，按当前序号预计为 V9，调整 `history_seq` 的非空约束，使新记录可以把它置空。新记录的首尾消息引用也为空，`state_data` 写入新版本化格式。已有 V8 的两种存储形态约束允许这种完整 JSON 状态形态，迁移时需要核对实际约束。

旧 `state_data`、`history_seq`、消息区间列和 `chat_model_message` 继续服务兼容读取，保留原内容。新成功调用的写路径只写完整状态快照。会话删除继续通过既有外键级联清理各版本 checkpoint 和消息窗口。历史列和消息表的物理清理作为另一次数据迁移处理。

## 旧数据兼容

兼容处理仅针对存量格式，目的是将此前可恢复的成功调用内容转为新调用的初始状态。新格式已经包含完整状态，读取路径直接使用快照内容。

### 旧 JSON 快照与消息区间快照

旧 JSON 格式从 `state_data.messages` 解码。旧消息区间格式按同一 Run 内的首尾消息位置读取，复用现有的包含两端的查询规则。其他业务状态初始化为空。

存量快照中存在调用中途形成的摘要快照，因此兼容恢复使用旧 `history_seq` 补齐边界之后的历史，但只纳入状态为 COMPLETED 的 Run。快照本身也选择关联 COMPLETED Run 的最新可用记录，失败或中断 Run 的旧快照跳过。由此恢复的是此前成功调用的上下文。

如果旧快照之后还有其他已成功完成且未保存 checkpoint 的存量 Run，也按运行顺序补入。这一步沿用现有历史消息配对逻辑，保留完整工具批次和已确认回复。旧快照本身的内容原样解码，快照内已经存在的历史摘要按原内容保留。

兼容过程产生本次调用的初始状态，新的 checkpoint 在这次调用成功后写入。数据来源标记表示曾从旧快照还原，以沿用其系统指令行为。

### 只有旧历史的会话

没有 checkpoint 且存在历史的会话，只回放 COMPLETED Run 作为初始消息，业务状态为空。数据来源标记使用当前的“历史回放”语义，Agent 在此前消息之前加入配置的系统指令。只有未完成 Run 的会话从空状态开始。

这些兼容规则保留了原有“旧摘要加后续成功回答”和“V1/V2 历史迁移后续问”的能力，同时使新调用遵循用户选定的成功调用边界。

## 验证标准

优先更新现有测试，补充能够发现此次语义回归的用例。

1. 成功调用保存完整消息、摘要和自定义状态，重启后的首次 Hook 能读取业务状态，最终回答只出现一次。
2. 包含多次模型和工具调用的一轮，在结束前 checkpoint 数量保持原值，成功后增加一份。
3. A 成功、B 失败或取消、C 续问时，C 恢复 A 的状态，原始历史仍能查询 B 的执行记录。覆盖尚无成功调用的场景。
4. 快照写入失败时，最终历史回答、快照和 COMPLETED 状态全部回滚，已有快照可正常读取。
5. 状态轮次在新调用中从 1 开始，输入和最终回答使用既有消息归并语义，系统指令和摘要顺序符合约定。
6. 消息 parts、metadata、工具错误标记以及 JSON 业务状态经过保存与恢复后符合编码契约。
7. 旧 JSON、旧消息区间、中途摘要快照、只有旧历史的会话可以接续成功上下文，首次新成功调用写入新格式。覆盖旧失败 Run 位于最近记录的场景。
8. 两个会话状态隔离，同一会话活动调用约束继续有效，删除会话清理各版本持久化数据。

实施时运行已有状态、摘要、Agent 集成测试及 `PostgresSaverIT`。重点观察 checkpoint 数量、最终状态内容和事务后的数据库状态。

## 设计者补充的决定

以下内容由设计者依据现有代码提出，供用户在批准文档时确认。

- 复用自增 bigint checkpoint ID 和当前 PostgreSQL 存储。
- 业务状态使用 JSON 数据类型，消息复用 SessionEventCodec。
- 当前系统指令随工作消息保存和恢复的行为纳入设计。
- 存量旧格式保留读取能力，旧数据恢复仅纳入成功调用的后续历史。
- 当前接口服务最新 checkpoint 恢复，接口规模按这一实际入口设计。

实现者可决定具体类名、辅助方法和 JSON codec 的拆分，前提是职责直接、复用现有实现并维持模块依赖方向。
