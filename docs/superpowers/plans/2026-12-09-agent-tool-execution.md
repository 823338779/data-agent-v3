# Agent Tool Execution Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 在当前 agent 工程中，让 ReactAgent 持有工具和生命周期配置，Manager 只执行调用方传入的工具批次。

**Architecture:** ReactAgent.Builder 声明唯一工具上限；ReactLoop 组装实际模型请求并绑定当前运行的生命周期。Manager 不持有配置，普通调用与恢复调用共享显式入口；应用和工作流显式声明内置工具。

**Tech Stack:** Java 17 源码、Spring AI 2.1.0、Spring Boot 4.2.0、Reactor、JUnit/Mockito/AssertJ，使用已有 Maven Wrapper 和本机 JDK 21 验证。

**Spec:** [Agent 工具声明与执行流程分离](../specs/2026-12-09-agent-tool-execution-design.md)

## Global Constraints

- 聊天和节点都只能使用 Builder 已声明的工具，拦截器只能缩小范围，同名回调使用声明时的原实现。
- 不新增框架或依赖，不改变工具名、前端协议、数据库列；Java 不使用 var。
- 保持回执、SSE、Hook、拦截器重试与暂停恢复的业务顺序。
- 用户要求修改当前工程；在干净的 `runtime-impl` 分支原地执行，不另建工作树，不推送。
- 验证命令前设置 `JAVA_HOME=/Users/xunbao/Library/Java/JavaVirtualMachines/openjdk-21.0.2/Contents/Home`；Wrapper 无执行位，使用 `bash mvnw`。
- 每个任务完成后提交相关文件；任务间不保留生产兼容入口。核心 API 变更与所有调用点迁移必须一次完成以保证可编译。

## Review Focus

- 空工具声明不能因模型默认选项、内置工具或模型短路响应而获得额外能力；任务 1 用空集合/外来回调/短路批次测试覆盖。
- 预先创建但未订阅的备用流不能覆盖实际请求；任务 1 保留主/备用子集测试。
- 已暂停的批次不能因恢复或工具撤下扩大范围、部分执行或误报成功；任务 2 覆盖元数据缺失/收缩/撤下及错误提示。
- 普通工具改目标为控制工具不能误触发暂停或 handoff；任务 1 覆盖控制工具重定向和独立 handoff。
- 监听器异常和回执存储失败必须区别处理；任务 3 结合多 Agent 交错调用覆盖依赖隔离及后续调用跳过。

## 文件与接口

代码路径均相对本仓库。现有文件保持职责，不引入注册中心。

- `backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactAgent.java`：新增 `tools(ToolCallback...)` / `tools(List<? extends ToolCallback>)`、`toolCallListeners(...)` 和异常处理器配置，清单替换与构建快照。
- `backend/runtime/src/main/java/com/dataagent/runtime/toolexecutor/ToolCallLifecycle.java`：新增 record，字段 `List<ToolCallLifecycleListener> listeners`、`ToolExecutionExceptionProcessor exceptionProcessor`、`ObjLongConsumer<ToolResultPart> saveReceipt`。
- `backend/runtime/src/main/java/com/dataagent/runtime/toolexecutor/AgentToolCallingManager.java`：公开无参构造，唯一批次入口 `executeToolCalls(Prompt, ChatResponse, List<ToolInterceptor>, ToolCallExecutionContext, ToolCallLifecycle): ToolExecutionResult`；Prompt 显式承载当次工具和公开上下文，生命周期单独传入。保留结构校验及专用 `invokeAskUser`，删除注册/配置/prepare API。
- `backend/runtime/src/main/java/com/dataagent/runtime/agent/ReactLoop.java`：组装选项、统一工具范围、运行上下文、生命周期、暂停元数据及 handoff；用 `boolean nodeExecution` 区分事件/Hook 策略。
- `backend/runtime/src/main/java/com/dataagent/runtime/agent/ToolScopeChangedException.java`：恢复范围无效时的业务异常，携带新建会话提示，聊天及工作流顶层转为失败事件。
- `backend/runtime/src/main/java/com/dataagent/runtime/workflow/NodeContext.java`：删除 `runReact`/`ReactRunner.run` 中工具集合参数。
- `backend/tool/src/main/java/com/dataagent/tool/workflow/StartWorkflowTool.java`：构造仅接收描述 Map；`parse(String): Selection` 返回 `Selection(String workflow, String request)`；`call` 拒绝普通执行。
- `backend/app/src/main/java/com/dataagent/app/config/ChatConfiguration.java`、`api/ChatService.java`：业务工具和监听器直接装配 Agent，配置接口直接消费排序后的业务工具清单。
- `backend/app/src/main/java/com/dataagent/app/workflow/WorkflowChatRuntime.java`：接收业务工具清单，按已构建图目录组装聊天工具，在 build 前整体传入 Builder；节点仍独立覆盖工具。处理恢复范围异常提示。
- `backend/app/src/main/java/com/dataagent/app/workflow/DbtModelingWorkflow.java`：注入所需 Git/ReadSkill 回调，按 spec 直接声明三个 Agent 的工具。
- `backend/app/src/test/java/com/dataagent/app/agent/AgentToolScopeTest.java`：新增范围与声明行为测试；其余受影响测试原地迁移。

### Task 1: 统一工具配置与无状态执行入口

**Files:** 上述生产文件（恢复专用异常留给任务 2）；`AgentToolScopeTest`、`AgentInterceptorParityTest`、`ToolInterceptorSemanticsTest`、`WorkflowReactResumeTest`、`DbtModelingWorkflowTest`、`AgentExtensionsTest`、`ChatSummarizationTest`、`AskUserBatchIT` 及相关构造调用测试。

**Interfaces:** 产出上述 Builder、ToolCallLifecycle、Manager.executeToolCalls、StartWorkflowTool.parse 与无工具参数的 ReactRunner；任务 2/3 使用它们。

- [x] 先新增使用现有 API 的行为测试：`emptyAgentDoesNotAdvertiseImplicitTools` 断言模型收到空工具清单；`modelInterceptorCannotReplaceDeclaredCallback` 断言替换实现未执行；`chatRejectsWholeBatchOutsideEffectiveTools` 断言非法批次没有执行合法工具。
- [x] 运行 `bash mvnw -q -pl backend/app -am -Dtest=AgentToolScopeTest -Dsurefire.failIfNoSpecifiedTests=false test`，确认失败来自上述新行为。
- [x] 新增生命周期 record，迁移 Agent 配置与 Manager 唯一入口；保存现有执行顺序，删除 Manager Builder、工具目录、Spring 接口与私有上下文键。
- [x] ReactLoop 对每个实际模型请求按声明名称映射回原回调，过滤/去重；统一整批验证并为正常执行组装生命周期；`ask_user` 改为显式声明。
- [x] 解耦 StartWorkflowTool.parse 与 handoff；更新 NodeContext、Spring 装配、dbt 工具构造注入、ChatService 工具列表，迁移全部受影响测试使编译通过。
- [x] 扩充测试：Builder 替换/不可变快照/重复名称/returnDirect；显式 ask_user；主备用流预声明不同工具名、只执行实际订阅子集；同名新回调不可替换；控制调用重定向产生错误且不启动。
- [x] 运行任务测试与单元测试：`bash mvnw -q -pl backend/app -am test`。Expected: 所有默认单元测试通过；IT 留到任务 3。
- [x] 提交：`refactor: make agents own tool execution configuration`。

### Task 2: 保留暂停批次范围与明确恢复失败

**Files:** `ReactLoop.java`、`ToolScopeChangedException.java`、`WorkflowChatRuntime.java`、`PostgresSaver.java`、`AgentToolResumeScopeTest.java`、`WorkflowResumeScopeTest.java`、`WorkflowReactResumeTest.java`、`backend/app/src/test/java/com/dataagent/persistence/service/CheckpointJsonTest.java`、相关恢复 IT。

**Interfaces:** 消费任务 1 的 Agent 工具集合、执行入口；使用原助手消息 metadata 键 `runtime.allowedToolNames` 保存本轮有效名称，不修改 PendingQuestion/CheckpointState 结构。

- [x] 添加恢复测试：原批次元数据只声明 `read`，剩余调用包含 `write` 时，在任何工具执行前拒绝；旧快照有剩余工具而无范围时报告新建会话；旧快照只有问题时允许恢复。
- [x] 运行 `bash mvnw -q -pl backend/app -am -Dtest=AgentToolResumeScopeTest,WorkflowResumeScopeTest,WorkflowReactResumeTest -Dsurefire.failIfNoSpecifiedTests=false test`，确认新恢复测试失败。
- [x] 暂停保存前由运行时覆盖范围元数据；恢复将其与当前声明取交集，整批验证后调用同一个 Manager 入口，使用新 Run 上下文与生命周期；用户回答匹配和执行顺序保留。
- [x] 对范围缺失/工具撤下抛 ToolScopeChangedException；聊天沿用失败持久化规则；工作流在同一事务中归还 WAITING、清除本次 answer 并标记 Run 失败。SSE 提供新建会话提示，不清空旧 pending/草稿。
- [x] 补充工具撤下、当前 Run 身份、有效子集、元数据被 Hook 预填后覆盖、消息序列化往返，以及节点轮次预算/输出时机测试。
- [x] 运行 `bash mvnw -q -pl backend/app -am -Dtest=AgentToolResumeScopeTest,WorkflowResumeScopeTest,WorkflowReactResumeTest,CheckpointJsonTest -Dsurefire.failIfNoSpecifiedTests=false test`。Expected: 所有选中测试通过。
- [x] 提交：`fix: preserve declared tool scope across suspended runs`。

### Task 3: 隔离、应用恢复回归和文档收尾

**Files:** `AgentToolScopeTest.java`、`ToolInterceptorSemanticsTest.java`、`AskUserBatchIT.java`、`DbtWorkflowIT.java`、`docs/agent-extensions.md`；必要时修正任务 1/2 相关生产文件。

**Interfaces:** 对任务 1/2 的完整链路做回归，不再添加公开生产 API。

- [x] 添加两 Agent 共用同一 Manager、不同工具/监听器/异常处理器交错执行测试；断言回执和通知归属正确。
- [x] 添加回执写入失败停止后续调用、失败/跳过通知，以及监听器异常不阻断结果的行为测试；若发现缺陷先观察失败后修正。
- [x] 更新 `docs/agent-extensions.md`，说明 Builder 清单替换、内置工具显式声明、统一范围、Manager 参数、旧待答兼容边界；移除旧 Builder 示例。
- [x] 运行 `bash mvnw -q -pl backend/app -am test`。Expected: 默认单元测试全部通过。
- [x] 运行 `bash mvnw -q -pl backend/app -am -Dtest=AskUserBatchIT,DbtWorkflowIT,WorkflowCheckpointIT -Dsurefire.failIfNoSpecifiedTests=false test`。Expected: 集成测试通过；若 Docker/依赖不可用，记录具体环境原因，继续可执行的验证并如实报告。
- [x] `git diff --check` 并搜索旧 API 残留，确认生产和测试均已迁移。提交：`test: verify isolated tool lifecycles and workflow recovery`。
- [x] 按 executing-plans 发起一次独立整体代码审阅；重要缺陷以失败测试复现后修复，重新运行受影响检查。保留当前工程中的提交，不推送。

## 自查

Spec 1–5 对应任务 1，Spec 6 对应任务 2，Spec 7–9 对应全部任务及最终验证。所有任务沿用同一个 Manager 入口和生命周期 record；控制工具保留独立分支；无新的数据库列、依赖或兼容入口。

## 实施验证记录

- 任务 1：136 个默认单元测试通过。
- 任务 2：20 个定向测试通过；新增工作流拒绝恢复后归还 WAITING 的事务路径，保留原问题和草稿。
- 任务 3：155 个默认单元测试通过；新增并发 Agent 隔离、回执失败、监听器异常、空 options 和 returnDirect 覆盖。
- PostgreSQL 集成测试已尝试，Testcontainers 未找到 Docker 环境（`/var/run/docker.sock` 不存在），数据库事务行为暂未完成运行验证。
- `git diff --check` 通过；生产和测试中无 Manager Builder、prepareToolExecution、modelOptions、nodeTools 旧调用。

## 最终审阅与验证

独立审阅发现三项 Important，均已以失败测试复现并修复：

1. 供应商 hostedTools / extraBody 工具入口绕过 Builder：默认选项和拦截器入口均拒绝；真实 Responses / Chat Completions 客户端接本地 HTTP 服务，确认违规配置没有发出请求。
2. 并发备用模型请求串用工具范围：将来源 ID 绑定响应 metadata，只从最终接受的响应确定范围；落选分支不影响执行，混合不同配置的响应被拒绝。顺序 onErrorResume 原测试继续通过。
3. 全新 options 丢失当前工具上下文：合并当前 Run 的公开上下文与请求覆盖字段；覆盖聊天和节点、空上下文和自定义上下文。

最终命令：`JAVA_HOME=/Users/xunbao/Library/Java/JavaVirtualMachines/openjdk-21.0.2/Contents/Home bash mvnw -q -pl backend/app -am test`，**181 tests，0 failures，0 errors，0 skipped**。`git diff --check` 通过。没有遗留 Critical/Important/Minor 审阅项。13 项数据库 IT 因 Docker 不可用未进入测试主体，事务回滚/重试仍需在有 Docker 的环境运行，不能据此声称已验证。

## 实施决定

- 按用户要求修改当前干净的 runtime-impl 分支，没有另建工作树；因此不具备单独工作树的隔离。
- 模型默认工具回调、供应商托管工具及已知 raw 工具入口不能绕过 Builder；调用方需迁移工具配置。runtime 直接引用工程已使用的 spring-ai-openai 模块，以校验当前支持的两种协议；不引入新的外部库或版本，代价是 runtime 对这个已有供应商模块的编译依赖。其余 extraBody 参数保留，新供应商的工具入口需要显式接入约束。
- 工作流的工具范围恢复失败采用专用事务归还 WAITING，并只将本次 Run 标记失败；这是保留原问题和草稿所必需的例外。数据库行为的运行验证受 Docker 环境限制。
- 多路模型拦截器需保留响应 metadata；不同配置的响应不允许混合，以免工具范围归属不明。丢弃 metadata 的多路改写需要迁移。
- 保留当前分支中的本地提交，不合并、不推送。

## 用户后续调整：节点输入输出进入 state

用户确认使用 state 中的固定 `input/output` 字段。删除 ReactAgent/Builder 的输入输出回调成员，NodeContext 从工作流业务状态读取 `input` 并仅在完成后写入 `output`。dbt 三个节点在自己的节点逻辑中准备输入、消费输出；暂停和迭代预算保持原语义，无需修改数据库结构。

- [x] 将暂停恢复用例迁为直接读写 state，先复现旧实现仍要求输入输出回调的失败。
- [x] 删除回调成员和 Builder 方法，迁移 dbt 节点及所有调用点；暂停时不能泄漏上一个节点的输出。
- [x] 定向验证 WorkflowReactResumeTest、WorkflowResumeScopeTest、DbtModelingWorkflowTest。
- [x] 运行默认单元测试并检查旧调用残留。181 个单元测试通过（0 failures/errors/skips），`git diff --check` 通过，backend 中已无 nodeInput/nodeOutput 声明或调用。
