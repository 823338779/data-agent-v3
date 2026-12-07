# 主聊天 ask_user 无 Graph 实现计划

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**目标**　普通聊天真实执行一次 `AskUserTool.call()`。暂停后即使重启进程，用户仍能回答，模型收到原工具调用的结果。

**架构**　工具产生 `UserInputRequired`，主聊天执行器从拦截链取回这次真实调用的信号。`ReactAgent` 负责结束当前请求及在下一请求中完成工具批次。账号会话快照保存模型消息和可选的 `chatPending`。

**技术栈**　Java 17、Spring AI 2.1.0、JUnit 5、AssertJ、PostgreSQL、Testcontainers。命令均在 `agent/` 仓库根目录的 PowerShell 执行。

**设计**　[主聊天通过 ask_user 提问和接收回答](../specs/2026-12-08-ask-user-tool-design.md)

## 全局约束

- 普通聊天的提问和恢复独立于 Graph。工作流启动邀请、子 Agent、旧检查点以及单独的工具审批保留原入口。
- 现有模型工具名、前端反馈字段和数据库列继续使用。每批最多一次提问，其他工具等到整份反馈通过校验才执行。
- 新写 Java 使用显式类型。每项提交只选择本项差异，特别是当前有本地编辑的 `HumanInTheLoopHook.java`。

## 评审重点

| 条件 | 验证 |
| --- | --- |
| 拦截器重试、短路返回、吞掉或替换信号、改写调用身份 | 任务 1 验证回调次数和信号来源。不能因伪造信号落库或执行同批写操作。 |
| 同一会话的两个问题复用模型调用 ID，或两次并发提交 | 任务 2、4 验证 interruptionId、账号会话锁和过期反馈，至多一次有效推进。 |
| 入库失败，或用户在提问后重启服务并刷新页面 | 任务 4 验证公开问题与已提交快照对应，模型历史仍保留完整批次。 |
| 混合批次乱序反馈、遗漏决定、修改参数或拒绝 | 任务 3 验证先全量校验、再调度，结果按模型原顺序排列。 |
| 已注册工作流中的普通追问、启动邀请、老格式待答记录 | 任务 2、4 验证按记录格式及邀请标志路由，普通回答不能授权启动。 |

## 文件位置

以下前缀均相对于仓库根目录。后续每项给出所用目录和文件名。

| 前缀 | 目录 |
| --- | --- |
| Tool | `backend/tool/src/main/java/com/dataagent/tool/workflow/` |
| Model | `backend/model/src/main/java/com/dataagent/model/` |
| Runtime | `backend/runtime/src/main/java/com/dataagent/runtime/` |
| Persistence | `backend/persistence/src/main/java/com/dataagent/persistence/service/` |
| App | `backend/app/src/main/java/com/dataagent/app/` |
| Tests | `backend/app/src/test/java/com/dataagent/app/` |

各任务使用同一条测试命令，把 `$cases` 设为该项给出的类名或方法选择器。显式选择 `*IT` 才能在本次 Surefire 调用中验证集成测试。运行数据库用例需要能启动 `postgres:16-alpine` 的 Docker 环境。

```powershell
.\mvnw.cmd -pl backend/app -am "-Dtest=$cases" "-Dsurefire.failIfNoSpecifiedTests=false" test
```

---

### 任务 1 · 从真实提问回调取得暂停信号

**文件**　新增 Tool 下的 `UserInputRequired.java`。修改 Tool 下的 `AskUserTool.java`、Runtime 下的 `toolexecutor/AgentToolCallingManager.java` 和 Tests 下的 `agent/ToolInterceptorSemanticsTest.java`。

**接口**　新增 `UserInputRequired extends RuntimeException`，提供 `String question()` 和 `List<String> options()`。执行器新增 `UserInputRequired invokeAskUser(Prompt prompt, AssistantMessage.ToolCall call, List<ToolInterceptor> interceptors, ToolCallExecutionContext context)`。方法返回它从指定回调捕获并验证的信号，供任务 4 构造待答记录。

- [ ] 在 `ToolInterceptorSemanticsTest` 新增 `invokesAskUserOnceThroughInterceptors`。用计数回调代理真实 `AskUserTool`，覆盖正常与重试路径。断言 `assertThat(invocations).hasValue(1)`、`assertThat(signal.question()).isEqualTo("查哪一周？")`、`assertThat(signal.options()).containsExactly("上周", "本周")`。空白问题应抛参数异常。
- [ ] 增加拦截链用例：直接返回缓存、吞掉真实信号、另抛一个同值信号、把 ID 或名称改成写工具，均应失败。断言 `assertThat(writes).hasValue(0)`、`assertThat(receipts).isEmpty()`。先用 `$cases='ToolInterceptorSemanticsTest'` 运行，确认新增 API 缺失或旧回调异常导致红灯。
- [ ] 实现工具校验、提取问题及选项、抛出信号。执行器复用已有回调解析、公开上下文和 `InterceptorChain.chainToolInterceptors`。首次进入真实回调前校验调用身份，重试复用此次调用结果；仅接纳从该回调抛出并穿过整条拦截链的同一信号实例。保留非暂停异常的失败语义。提问专用入口跳过普通回执提交和前端工具事件，普通工具仍用原执行入口。
- [ ] 复跑同一选择器，确认原有审批、拦截器断言和新增用例均通过。仅提交本项改动，提交说明 `feat: execute ask_user through the tool interceptor chain`。

### 任务 2 · 将聊天待答记录写入和读出会话快照

**文件**　修改 Model 下的 `persistence/CheckpointState.java`、`workflow/PendingQuestion.java`，Runtime 下的 `agent/OverAllState.java`，Persistence 下的 `ChatCheckpointService.java`，App 下的 `PostgresSaver.java` 及 Tests 下的 `persistence/PostgresSaverIT.java`。

**接口**　扩展 `CheckpointState.SystemState(List<Message> messages, Map<String,Object> workflow, PendingQuestion chatPending)`，保留现有双参数构造器。运行时提供 `PendingQuestion chatPending()` 和 `void setChatPending(PendingQuestion pending)`，用 null 表示当前没有待答问题。新增 `PendingQuestion.verifyAgainst(AssistantMessage batch)` 校验新格式与原始批次的归属。

- [ ] 在 `PostgresSaverIT` 增加 `roundTripsChatPendingWithoutWorkflow`，写入最后含 Q7 的助手消息与待答对象并重新加载。验证 `assertThat(loaded.system().chatPending()).isEqualTo(pending)`、`assertThat(loaded.system().workflow()).isEmpty()`、`assertThat(snapshot.getPendingQuestion()).isEqualTo(pending)`。检查 `workflow_state` 顶层只有 `chatPending`、`model_messages` 保留原批次。另测过期 ID、跨账号提交以及篡改 review 的名称或参数均无法恢复。
- [ ] 用 `$cases='PostgresSaverIT,ParentChildCheckpointIT'` 运行，确认新格式失败并记录旧格式用例基线。
- [ ] 在 `ChatCheckpointService.put/decode` 对新记录编解码 `chatPending`，原始消息沿用 `CheckpointJson`。空记录沿用当前格式，旧 `child.messages` 的编解码保持可读。构造和复制 `OverAllState` 时携带新字段；工作流未注册时保留新字段。
- [ ] 在 `PostgresSaver.begin/snapshot` 优先处理新的待答记录。`begin` 在现有会话锁内用两个 ID 匹配反馈，再调用 `verifyAgainst`：主项必须是原批次的 ask_user 且允许 RESPONDED，各 review 的 ID 唯一，名称和参数匹配原项。新格式直接受理，旧格式才走原来的检查点校验。查询历史使用同样的读取优先级。
- [ ] 复跑本项选择器，验收新旧快照都可恢复。仅提交本项改动，提交说明 `feat: persist pending questions in chat session snapshots`。

### 任务 3 · 将用户回复结算为原批次的工具结果

**文件**　修改 Runtime 下的 `workflow/HumanInTheLoopHook.java` 和 Tests 下的 `workflow/AskUserInterruptionTest.java`。此任务只抽取现有恢复方法中从决定校验到生成工具消息的公共逻辑。

**接口**　在现有 Hook 增加 `List<Message> resumeChatBatch(List<Message> messages, PendingQuestion pending, WorkflowFeedback feedback, String answer, Instant receivedAt, List<ToolCallback> available, BatchExecutor executor)`。接收任务 2 的普通消息与待答记录。旧 `resume(...)` 保留原检查点绑定校验，可与新入口共用已核对批次的结算逻辑。新入口不构造图状态。

- [ ] 编写 `settlesChatBatchWithoutGraph`：原批次顺序为 W1、Q7，反馈反序给出。回答为“上周”时断言 `assertThat(resultIds).containsExactly("W1","Q7")`、`assertThat(answerResult.responseData()).isEqualTo("上周")`、`assertThat(dispatchedIds).containsExactly("W1")`。拒绝 W1 则派发列表为空；编辑 W1 则实际执行参数与批准参数相同。
- [ ] 对缺少决定、重复决定、空回答、非法编辑参数和恢复时新出现的审批要求逐一断言 `assertThat(dispatches).isEmpty()`。用 `$cases='AskUserInterruptionTest,HumanApprovalIT'` 确认新入口尚未满足测试。
- [ ] 新入口检查 `pending.matches(feedback)`、原批次归属及全部决定，再复用现有的调用 ID 映射、审批绑定与按序结果拼装。纯提问支持文本反馈。保留工具调用以外的助手消息片段、元数据及 `receivedAt`。回答直接构成 Q7 结果。继续使用已有 `BatchExecutor` 派发余项。
- [ ] 复跑本项选择器，确认纯聊天和旧父子检查点用例均通过。仅提交本项差异，提交说明 `feat: settle chat tool batches from user feedback`。

### 任务 4 · 接入 ReactAgent 并验证跨进程问答

**文件**　修改 Runtime 下的 `agent/ReactAgent.java` 和 Tests 下的 `config/ChatInterruptionIT.java`、`persistence/HumanApprovalIT.java`。本项连接前三项接口。

- [ ] 扩充 `ordinaryChatCanAskAndResumeAcrossProcessRestartsWithoutAWorkflow` 的 wait、respond、replay 三个阶段。wait 验证真实回调进入一次、数据库使用新格式，SSE 和历史只展示一次问题；respond 验证 `assertThat(responses).hasSize(1)`、结果 ID 等于原调用 ID、回答未作为独立 `UserMessage` 进入模型上下文且回调没有重入；replay 验证再次提交被拒。加一例下一轮复用同一 Q7 时旧 interruptionId 仍被拒绝。
- [ ] 在审批集成测试中通过公开聊天入口发送 `[write, ask_user]`。暂停前断言 `assertThat(writes).hasValue(0)`。用两个并发请求回复同一个问题，断言只有一次有效恢复、`assertThat(writes).hasValue(1)`。另覆盖提交待答快照失败无可答事件、同批未知工具或多个 ask 被拒、注册工作流后的普通追问和带启动标志的邀请分别进入约定路径。先运行 `$cases='ChatInterruptionIT,HumanApprovalIT'`，确认旧实现无法满足新快照及回调断言。
- [ ] 在 `ReactAgent.execute` 的 afterModel 与现有 `humanReview.interrupt` 之间，用最终助手消息、实际模型请求提供的回调校验完整批次。普通提问先调任务 1 接口；对于同批其他工具从 `humanReview.allowedDecisions` 收集 review。生成新的 interruptionId；从真实信号取得问题及选项。已有注册工作流且原请求明确邀请启动时走现有邀请路径，普通提问不授予启动权。
- [ ] 暂停时使用任务 2 接口写待答对象，用 `executedRequest.get().toPrompt()` 确认本轮实际使用的工具和上下文。快照保留持久对话消息并以原始助手批次收尾，临时模型指令沿用当前运行时的处理方式。将可见文字单独传给 `saver.finishCompleted`；保留现有结束 Hook 语义，确保其可见消息处理不会覆盖快照所需批次。事务提交后才发出带待答信息的完成事件。在普通聊天路径取消对旧 `interrupt` 的二次处理。
- [ ] 下一请求在追加 `UserMessage` 之前识别 `state.chatPending()`。调用任务 3 接口，复用 `resumeChatTools` 中已有的实际派发与回执处理，按返回的模型消息继续循环。完成结算后清空该运行的待答字段，沿用现有成功提交与失败处理。旧检查点仍用原分支。
- [ ] 复跑本项选择器，再用 `$cases='ToolInterceptorSemanticsTest,OverAllStateTest,PostgresSaverIT,AskUserInterruptionTest,ChatInterruptionIT,HumanApprovalIT,ParentChildCheckpointIT'` 执行联合回归。查看各模块 Surefire 汇总，确认目标类均执行，Failures 和 Errors 均为 0。核对普通问答写入的 JSON 不含图节点、游标或子检查点字段。仅提交本项改动，提交说明 `feat: resume ordinary ask_user calls without graph state`。
