# Spring AI Alibaba 2.1.0.1 的 Agent 检查点与当前实现对照

本文记录 2026-12-04 重构前的调研基线；本地实现已按 [完整状态设计](superpowers/specs/2026-12-04-agent-checkpoint-design.md) 重构，旧代码位置仅用于说明当时的对照。

同一个 `threadId` 发新消息时，`ReactAgent` 会在配置了 Saver 的前提下读取最新检查点、合并消息，再从图的 `START` 开始新一轮。要从已经保存的下一节点继续执行，调用方需要显式开启恢复，或者指定检查点 ID。源码以 `v2.1.0.1`（提交 `ca819dc541f1f84112180d98148ed2efa0fbe986`）为准。 [发布记录](https://github.com/alibaba/spring-ai-alibaba/releases/tag/v2.1.0.1)、[官方检查点文档](https://www.java2ai.com/docs/frameworks/graph-core/core/persistence/#查询和恢复)、[GraphRunnerContext](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/GraphRunnerContext.java#L144-L167)

## Agent 如何接到图运行时

- `ReactAgent.call(...)` 把输入转为消息，调用继承来的 `Agent.doInvoke(...)`。`Agent` 的 `invoke`、`invokeAndGetOutput`、`stream` 都将输入和运行配置交给 `CompiledGraph`。字符串等消息入口构造 `messages` 和最后一条用户消息的 `input`，`Map` 形式的 `invoke/stream` 则直接转交。图最终由 `GraphRunner` 执行，`GraphRunnerContext` 决定入口。 [ReactAgent](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-agent-framework/src/main/java/com/alibaba/cloud/ai/graph/agent/ReactAgent.java#L334-L336)、[Agent 的图调用](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-agent-framework/src/main/java/com/alibaba/cloud/ai/graph/agent/Agent.java#L505-L526)、[Agent 的消息输入](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-agent-framework/src/main/java/com/alibaba/cloud/ai/graph/agent/Agent.java#L590-L612)、[CompiledGraph](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/CompiledGraph.java#L1013-L1019)、[GraphRunner](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/GraphRunner.java#L129-L147)
- 普通 `ReactAgent.builder().build()` 的 Saver 字段默认为 `null`。构建时会把这个字段注册进自己的 `SaverConfig`，因此需要用 `.saver(...)` 或显式传入带 Saver 的 `CompileConfig` 才能跨调用保留检查点。显式 `.compileConfig(...)` 优先。单独新建 `CompileConfig` 时默认注册 `MemorySaver`，只在同一进程内保留数据。 [Agent Builder 字段](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-agent-framework/src/main/java/com/alibaba/cloud/ai/graph/agent/Builder.java#L108-L114)、[Agent Builder 构建过程](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-agent-framework/src/main/java/com/alibaba/cloud/ai/graph/agent/Builder.java#L566-L578)、[SaverConfig.get()](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/checkpoint/config/SaverConfig.java#L34-L54)、[CompileConfig 默认值](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/CompileConfig.java#L49-L59)、[CompileConfig.checkpointSaver()](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/CompileConfig.java#L165-L172)、[官方 Agent 续聊示例](https://www.java2ai.com/docs/frameworks/agent-framework/tutorials/agents/#续聊检查点与长期记忆)

## 保存时机与保存内容

`ReactAgent.initGraph()` 将模型、工具和 Hook 注册为图节点。配置了 Saver 后，主图在 `START` 解析出入口时保存一次，在普通节点执行、状态更新和下一跳确定后继续保存。因此，一次包含多次模型和工具调用的提问会产生多个检查点。节点内正在输出的 token 不逐个触发这条保存路径。 [ReactAgent 建图](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-agent-framework/src/main/java/com/alibaba/cloud/ai/graph/agent/ReactAgent.java#L378-L462)、[入口保存](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/executor/MainGraphExecutor.java#L131-L139)、[节点完成后的保存](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/executor/NodeExecutor.java#L316-L334)

检查点包含 `id`、`state`、`nodeId`、`nextNodeId`，并可携带 `runtimeData` 和外置数据引用。`state` 默认覆盖图中的工作状态键，包括消息、业务数据和 Hook 写入的状态。`runtimeData` 用于待处理审批、子图和并行执行进度等恢复信息。`GraphRunnerContext.addCheckpoint()` 组织快照，`CompiledGraph.saveCheckpoint()` 通过存储能力提交，基础接口是 `BaseCheckpointSaver.put(config, checkpoint)`。普通节点完成时追加快照，暂停信息也可能更新当前快照。 [Checkpoint 字段与存储格式](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/checkpoint/Checkpoint.java#L45-L57)、[快照组装](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/GraphRunnerContext.java#L369-L396)、[存储提交](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/CompiledGraph.java#L705-L724)、[暂停信息保存](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/GraphRunnerContext.java#L533-L554)

PostgreSQL 使用 `GraphThread` 和 `GraphCheckpoint`。后者独立保存检查点 ID、线程关联、当前节点、下一节点和序列化状态。`state_data` 是 JSONB，读取代码从其中取出 `binaryPayload` 后经状态序列化器还原，再按版本解释状态内容。2.1.0.1 的 `checkpoint-v1` 将工作状态、运行信息和外置引用放入同一版本化载荷。按键外置、增量存储和不跟踪临时值属于可选配置。 [PostgreSQL 表结构](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/checkpoint/savers/postgresql/PostgresSaver.java#L133-L153)、[PostgreSQL 载荷还原](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/checkpoint/savers/postgresql/PostgresSaver.java#L518-L524)、[版本化状态](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/checkpoint/Checkpoint.java#L151-L170)、[按键存储配置](https://www.java2ai.com/docs/frameworks/graph-core/core/persistence/)

## 取哪个检查点，从哪一步运行

下表中的 `thread` 表示只含稳定 `threadId` 的 `RunnableConfig`，并假设图已配置 Saver。

| 调用方式 | 读取的状态 | 图的执行位置 |
| --- | --- | --- |
| `agent.invoke("下一条消息", thread)` | 读取该线程最新检查点，按状态键的归并策略合并新输入。没有检查点时以新输入建立初始状态。ReactAgent 的 `messages` 默认按消息 ID 合并。 | 从 `START` 开始。最新检查点有待处理审批时，拒绝开启新一轮。 |
| `agent.invoke(Map.of(), thread)` 或 `graph.stream(null, thread)` | 同样读取该线程最新检查点。图将 `null` 的输入 Map 归一化为空输入。 | 同样进入普通启动路径。空输入不触发恢复。 |
| `agent.invoke(Map.of(), thread.withResume())` | 恢复该线程当前最新检查点的状态。 | 从检查点的 `nextNodeId` 继续。若没有 Saver 或检查点，报错。 |
| `agent.invoke(inputs, thread.withCheckPointId(id))` | 精确恢复该线程下 ID 为 `id` 的检查点状态。恢复时可补充已注册状态策略的输入键。 | 从该检查点的 `nextNodeId` 继续。即使 `inputs` 非空，也走恢复路径。查不到指定检查点时报错。 |

`withResume()` 和 `Builder.resume()` 都设置 `HUMAN_FEEDBACK_METADATA_KEY`。只要配置中有这个元数据或 `checkPointId`，运行时就尝试恢复。`withResume()` 会保留已有的 `checkPointId`。已有 ID 的配置可以用 `withCheckPointId(null).withResume()` 恢复最新检查点。仅清除 ID 且配置中没有恢复元数据时，图从 `START` 开始。恢复时按已注册的状态策略将输入合入状态。 [RunnableConfig.withResume()](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/RunnableConfig.java#L265-L296)、[RunnableConfig.Builder.resume()](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/RunnableConfig.java#L486-L502)、[恢复与启动的判断](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/GraphRunnerContext.java#L144-L175)、[恢复位置和输入归并](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/GraphRunnerContext.java#L209-L236)、[OverAllState.input()](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/OverAllState.java#L231-L245)、[普通启动的状态读取](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/CompiledGraph.java#L855-L869)、[空输入归一化](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/CompiledGraph.java#L1135-L1154)、[ReactAgent 的消息归并策略](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-agent-framework/src/main/java/com/alibaba/cloud/ai/graph/agent/ReactAgent.java#L817-L825)

已保存的 `nextNodeId` 是 `END` 时，恢复会走结束分支。普通检查点写入前会清空配置里的检查点 ID，以追加新快照。指定历史 ID 可以从旧状态执行后续节点，例如附带新参数重新运行节点；后续写入可成为同一线程的新最新快照。需要显式创建历史分支时，用 `forkState(snapshot.config(), edits, asNode)`，再使用返回的配置继续，源快照受保留策略约束。 [结束和恢复分支](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/executor/MainGraphExecutor.java#L84-L105)、[普通快照追加](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/GraphRunnerContext.java#L375-L396)、[按历史检查点恢复的测试](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/test/java/com/alibaba/cloud/ai/graph/TimeTravelTest.java#L186-L206)、[forkState](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/CompiledGraph.java#L410-L443)

## PostgreSQL 如何选择记录

`BaseCheckpointSaver` 定义 `get`、`list`、`put` 和 `release` 等存储接口。图负责决定从哪里执行，Saver 负责读取对应的快照。PostgreSQL 普通读取约束在给定业务线程名、尚未归档的活动记录内。缺少 ID 时按 `checkpoint_seq DESC LIMIT 1` 选最新记录，带 ID 时限定 `checkpoint_id` 精确查询。两条读取路径使用相同的选择规则，未配置正文存储时走 `saver.get(config)`，配置正文存储时走 `getPinned(...)`。JDBC Saver 对缺省线程 ID 使用共同的 `$default` 值。 [BaseCheckpointSaver](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/checkpoint/BaseCheckpointSaver.java#L27-L62)、[CompiledGraph 读取分派](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/CompiledGraph.java#L651-L656)、[PostgreSQL SQL](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/checkpoint/savers/postgresql/PostgresSaver.java#L241-L262)、[PostgresCheckpointStorage](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/checkpoint/savers/postgresql/PostgresCheckpointStorage.java#L54-L64)、[PostgresSaver.getPinned()](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/checkpoint/savers/postgresql/PostgresSaver.java#L547-L551)、[AbstractJdbcCheckpointSaver.get()](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/checkpoint/savers/jdbc/AbstractJdbcCheckpointSaver.java#L155-L183)、[JDBC 缺省线程](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/checkpoint/savers/jdbc/AbstractJdbcCheckpointSaver.java#L390-L397)

## 暂停与人工审批

- 配置 `interruptBefore` 或 `interruptAfter` 可让图在指定节点附近暂停，执行位置由保存的检查点记录。恢复时上下文清空当前节点，下一节点仍使用检查点记录，避免在同一个边界再次触发静态中断。 [图执行器处理暂停](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/executor/MainGraphExecutor.java#L84-L118)、[恢复与中断判断](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/GraphRunnerContext.java#L209-L218)、[中断边界判断](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/GraphRunnerContext.java#L281-L295)
- 工具审批通过 `invokeAndGetOutput(...)` 或流返回 `InterruptionMetadata`。有 ID 的新暂停请求会写入检查点，可用 `getPendingInterruption(thread)` 查询当前等待项。提交人工决定时用 `RunnableConfig.builder(thread).addHumanFeedback(feedback).build()` 恢复。只调用 `withResume()` 可以找回等待位置，但它提交的是占位值。旧审批 ID、已处理的审批 ID，以及试图借历史检查点提交同一审批的请求会被拒绝。 [审批暂停写入](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/executor/NodeExecutor.java#L133-L151)、[查询当前等待项](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/CompiledGraph.java#L349-L358)、[恢复时校验审批](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-graph-core/src/main/java/com/alibaba/cloud/ai/graph/GraphRunnerContext.java#L161-L181)、[Agent 审批恢复与拒绝重复审批的测试](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-agent-framework/src/test/java/com/alibaba/cloud/ai/graph/agent/CheckpointContextCompactionTest.java#L159-L194)
- `ReactAgent.interrupt(...)` 还有一层 Agent 控制，它按 `threadId` 把中断信号或反馈写到 Agent 的内存状态，由 `InterruptionHook` 读取。持久化工具审批使用前述 `getPendingInterruption` 和 `addHumanFeedback` 接口。 [ReactAgent.interrupt()](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-agent-framework/src/main/java/com/alibaba/cloud/ai/graph/agent/ReactAgent.java#L300-L331)、[InterruptionHook](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-agent-framework/src/main/java/com/alibaba/cloud/ai/graph/agent/hook/InterruptionHook.java#L136-L176)

## 当前仓库的保存与恢复

本节按 2026-12-04 调研结束时的工作区读取，基于提交 `ada05f9` 及当时的未提交修改，包含 `V8__checkpoint_message_range.sql`。调研期间消息区间实现仍在更新，以下调用名和结构已按最后读取的版本核对。

当前入口为 `ChatService.stream()`，每次提问创建一个 `ReactAgent`。该 Agent 在最终模型回复通过校验、且没有工具调用时，调用 `Saver.finishCompleted()`。工具请求和工具回执在执行过程中分别写入原始历史。取消、失败和迭代耗尽走 `finishIncomplete()`。 [ChatService](/E:/IdeaProjects/agent-root/runtime-impl/backend/app/src/main/java/com/metricplatform/runtimeimpl/api/ChatService.java:81)、[ReactAgent](/E:/IdeaProjects/agent-root/runtime-impl/backend/agent-runtime/src/main/java/com/metricplatform/runtimeimpl/agent/ReactAgent.java:155)

`PostgresSaver.finishCompleted()` 的一个事务内依次完成四件事。

1. 写入原始历史中的最终回答，取得该回答的消息 ID。
2. 将最后一次模型输入加上最终回答写入 `chat_model_message`，按 `position` 保存顺序。
3. 调用 `saveCheckPoint(startMessageId, endMessageId)`，写入 `chat_checkpoint` 的首尾消息引用及 `history_seq`。
4. 将本轮运行标记为 `COMPLETED`。

该事务将最终回答、消息窗口、检查点和运行终态一起提交。检查点写入失败时，这组写入一起回滚。 [PostgresSaver.finishCompleted](/E:/IdeaProjects/agent-root/runtime-impl/backend/persistence/src/main/java/com/metricplatform/runtimeimpl/persistence/PostgresSaver.java:69)、[消息窗口保存](/E:/IdeaProjects/agent-root/runtime-impl/backend/persistence/src/main/java/com/metricplatform/runtimeimpl/persistence/service/ChatCheckpointService.java:28)

新格式中，每次回答会持久化一份完整的工作消息窗口，检查点通过首尾 ID 引用这个窗口。首尾 ID 指向 `chat_model_message`，查询使用同一个 `run_id` 内的 `position BETWEEN`，包含两端。最后的回答与原始历史共用消息 ID，`history_seq` 取该回答在 `ai_session_event` 中的序号。窗口可以包含系统消息和摘要，模型输入中的每条消息在写入窗口时都会生成新的存储 ID。 [ChatCheckpointMapper](/E:/IdeaProjects/agent-root/runtime-impl/backend/persistence/src/main/java/com/metricplatform/runtimeimpl/persistence/mapper/ChatCheckpointMapper.java:14)、[V8 迁移](/E:/IdeaProjects/agent-root/runtime-impl/backend/persistence/src/main/resources/db/migration/V8__checkpoint_message_range.sql:1)

下一次提问按以下步骤恢复。

1. `PostgresSaver.begin(sessionId, question)` 锁定会话，确认没有活动运行。
2. `restoreLatest(sessionId)` 按 `checkpoint_id DESC LIMIT 1` 选择最新检查点。
3. 新格式按首尾 ID 读取窗口，旧格式解码 `state_data.messages`，两者均使用 `SessionEventCodec` 还原消息。
4. 读取 `ai_session_event.seq > history_seq` 的后续历史，按运行分组交给 `ConversationTranscript.replayTurn()`。完整工具批次参与回放，半截助手输出和缺失任一回执的工具批次被过滤。
5. 创建新的 `runId`、保存当前提问。Agent 将恢复消息与当前提问组成状态，从首次模型调用开始执行。

没有检查点时，入口会回放原始历史。冷启动通过 `interruptActive()` 将遗留的活动运行标记为 `INTERRUPTED`。 [PostgresSaver.begin](/E:/IdeaProjects/agent-root/runtime-impl/backend/persistence/src/main/java/com/metricplatform/runtimeimpl/persistence/PostgresSaver.java:36)、[restoreLatest](/E:/IdeaProjects/agent-root/runtime-impl/backend/persistence/src/main/java/com/metricplatform/runtimeimpl/persistence/service/ChatCheckpointService.java:48)、[回放规则](/E:/IdeaProjects/agent-root/runtime-impl/backend/agent-runtime/src/main/java/com/metricplatform/runtimeimpl/helper/ConversationTranscript.java:89)、[冷启动处理](/E:/IdeaProjects/agent-root/runtime-impl/backend/persistence/src/main/java/com/metricplatform/runtimeimpl/persistence/PostgresSaver.java:124)

## 实现对照

| 维度 | Alibaba 2.1.0.1 | 当前实现 |
| --- | --- | --- |
| 持久化单位 | 图执行检查点 | 一次最终回答的工作消息窗口 |
| 普通保存时机 | 配置 Saver 后，主图入口及普通节点完成时 | 最终回答成功时，工具过程独立写原始历史 |
| 保存的数据 | 工作状态键、当前和下一节点，以及需要的运行信息 | 最后一次模型输入、最终回答、历史游标和消息区间引用 |
| 最新记录选择 | `threadId` 对应的 `checkpoint_seq` 最大值 | `sessionId` 对应的 `checkpoint_id` 最大值 |
| 新一轮提问 | 读取状态、归并新输入，从 `START` 执行 | 恢复消息窗口、补后续历史、创建新 Run、调用模型 |
| 显式断点继续 | `withResume()` 或具体检查点 ID，沿 `nextNodeId` 继续 | 当前入口覆盖新提问，尚无执行节点和显式恢复接口 |
| 历史版本 | 可以选择检查点，查询历史和创建历史分支 | 保留检查点记录，恢复入口固定选择最新记录 |
| 本轮中途生成摘要 | 写入图状态的摘要可随相应节点检查点提交 | 摘要进入工作消息，最终回答成功后随窗口提交 |
| 自定义业务状态 | 持久化图状态键，可配置外置或不跟踪 | 持久化范围为消息，`OverAllState.values` 属于本轮内存状态 |

上游的图状态与实际模型请求还有一个区别。Agent 配置的 `systemPrompt` 在构造模型请求时加入，检查点保存的是图状态。当前实现把系统消息加入工作消息列表，首次完成后随窗口保存，恢复过检查点时沿用其中的系统指令。因此，当前新建 Agent 的系统指令变更会受到既有会话快照的影响。 [Alibaba AgentLlmNode](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-agent-framework/src/main/java/com/alibaba/cloud/ai/graph/agent/node/AgentLlmNode.java#L257-L259)、[请求组装](https://github.com/alibaba/spring-ai-alibaba/blob/v2.1.0.1/spring-ai-alibaba-agent-framework/src/main/java/com/alibaba/cloud/ai/graph/agent/node/AgentLlmNode.java#L450-L460)、[本地系统指令恢复](/E:/IdeaProjects/agent-root/runtime-impl/backend/agent-runtime/src/main/java/com/metricplatform/runtimeimpl/agent/ReactAgent.java:144)、[本地工作状态](/E:/IdeaProjects/agent-root/runtime-impl/backend/agent-runtime/src/main/java/com/metricplatform/runtimeimpl/agent/OverAllState.java:12)

从运行行为看，当前实现已覆盖跨提问的上下文恢复。Alibaba 还把恢复细化到图节点之间。例如，模型已产生工具调用并保存检查点时，`nextNodeId` 可以定位到工具节点，显式恢复从这里继续。当前运行中断后，下次提问恢复已确认的消息，后续行动由新一轮模型决定。消息区间引用解决窗口定位，`nextNodeId` 解决执行位置，两者记录的信息不同。

## 验证记录

- 使用实际的 `spring-ai-alibaba-graph-core:2.1.0.1` 和 `MemorySaver` 运行两节点实验。首轮执行 A、B。同线程的新输入再次执行 A、B，并保留此前状态。恢复已到 END 的最新快照执行零个节点。指定 A 完成后的历史快照只执行 B。
- 在临时目录中复制当前后端源码，运行 `mvn -o -q -pl backend/app -am -Dtest=PostgresSaverIT -Dsurefire.failIfNoSpecifiedTests=false test`。最终结果为 8 个测试通过，失败、错误和跳过均为 0。测试覆盖消息 parts 和元数据、首尾 ID 区间、压缩后重启、工具配对回放、未完成运行、事务回滚及历史格式迁移。
- 验证结束后按文件内容核对，工作区后端源码与受测副本一致。上游 PostgreSQL 查询和编码语义依据发布标签源码，执行路径实验使用内存 Saver。
