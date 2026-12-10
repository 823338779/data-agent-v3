# Agent 工具顺序执行与快照恢复 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox syntax.

**Goal:** 让工具按接受的模型批次顺序执行，遇到提问才暂停、遇到启动才接管，并让工作流按快照直接恢复。
**Architecture:** 工具执行器只传递可信控制信号，`ReactLoop` 负责批次进度和控制分支。驱动器按快照回到节点，节点消费答复；只有启动成功后才关闭普通 ReAct 批次。
**Tech Stack:** Java、Spring AI、PostgreSQL、Fastjson2、SSE、React/Vitest。
**Spec:** [工具按序执行、暂停与工作流接管](../specs/2026-12-10-agent-ordered-tool-control-design.md)，含快照恢复修订 da96273。

## Global Constraints

- 不按工具名提前分流；任何回调前仍校验整批调用身份和实际提供范围。节点入口只裁剪本次有效列表。
- 不引入 `WaitKind` 的替代路由、工作流等待类型表、原始 ToolContext 序列化或额外执行引擎。
- 每批模型响应原调用 ID 顺序不变；问答同会话新 Run，接管使用原 Run；SSE 断开不取消。
- 快照和回执走 Fastjson2。未确认外部副作用不自动重放；不承诺跨崩溃恰好一次。不转换旧快照。
- 仅云端隔离工作区；部署、迁移现有数据库和修改主仓指针不在范围内。

## Review Focus

- 普通工具和拦截器不能伪造控制信号或把普通调用改造成提问/启动（任务 2）。
- 两次进入同名审阅节点时，第一次的回复不能推进第二次（任务 1）。
- 回复执行 B 后模型失败，原待答不可再触发 B（任务 3）。
- 已发布前序回执不因接管而丢失，混合批次刷新后后缀仍是未执行（任务 4）。
- 工作流启动持久化、快照写入或领取失败时不发对应成功事件（任务 3、4）。

## 任务 1：只用 WorkflowSnapshot 恢复节点

**文件：** `backend/model/src/main/java/com/dataagent/model/workflow/WorkflowSnapshot.java`，`backend/runtime/src/main/java/com/dataagent/runtime/workflow/{NodeContext,WorkflowDriver}.java`，`backend/persistence/src/main/java/com/dataagent/persistence/service/WorkflowStore.java`，`backend/app/src/main/java/com/dataagent/app/{PostgresSaver.java,workflow/DbtModelingWorkflow.java}`。
**接口：** `WorkflowSnapshot.pending()` 直接返回 `PendingQuestion`；`NodeContext.askHuman(PendingQuestion)` 首次保存，恢复时消费同一个答复。持久化投影取 `checkpoint->'pending'`；ReAct 帧直接标识节点内工具恢复。

- [ ] 先调整 `DbtModelingWorkflowTest`、`WorkflowCheckpointIT`、`DbtWorkflowIT`：新访问拒绝旧问题；恢复后只读查询原修改集且没有第二次写请求。运行对应测试得到红灯。
- [ ] 删除枚举、路由键和旧重载。保留节点/访问、答复 ID、领取与版本校验。提交节点用已保存的答复和原修改集状态区分首次提交与结果查询，未知状态不反向走提交。
- [ ] 运行聚焦用例，确认通过；提交本任务。

## 任务 2：统一控制信号并收敛节点工具范围

**文件：** `backend/tool/src/main/java/com/dataagent/tool/chat/{ToolControlSignal,UserInputRequired}.java`，`backend/tool/src/main/java/com/dataagent/tool/workflow/{StartWorkflowTool,WorkflowStartRequested}.java`，`backend/runtime/src/main/java/com/dataagent/runtime/agent/{ReactAgent,ReactLoop}.java` 与 `backend/runtime/src/main/java/com/dataagent/runtime/toolexecutor/AgentToolCallingManager.java`。
**接口：** `ToolControlSignal` 是不带业务字段的 unchecked 基类，两类信号分别存问题/选项和校验过的启动参数。执行器把当前调用和已完成结果交回上层，不写控制调用的错误回执。

- [ ] 在 `AgentToolScopeTest`、`ToolInterceptorSemanticsTest` 锁定：节点过滤后顶层列表不变；拦截器不能追加或伪造启动；真实控制信号不走普通失败、重试及跳过分支。
- [ ] 在 `nodeRunner` 生成有效工具副本，用同一集合约束请求构造、拦截器与恢复。在执行器中将实际回调产生的信号与原工具 ID/名称绑定；普通失败不改语义。将两条业务控制分支移入任务 3、4。
- [ ] 运行聚焦用例，确认通过；提交本任务。若控制入口需与下一个任务同时切换，保持旧入口只到相应测试通过的提交，不发布中间状态。

## 任务 3：按序执行、持久化断点、从后缀继续

**文件：** `ReactLoop.java`、`OverAllState.java`、`AgentToolCallingManager.java`、`AskUserResponse.java`、`Saver.java`、`PostgresSaver.java`、`CheckpointState.java`、`WorkflowSnapshot.java`、`CheckpointJson.java`、`ChatCheckpointService.java`、`WorkflowStore.java`。
**接口：** 系统类型 `ToolBatchProgress(List<ToolResultPart> receipts)（位置由回执数量决定）` 存储已确认前缀；原始批次与允许工具名沿用快照最后的助手消息，当前问题使用 `PendingQuestion.toolCallId()` 定位。前缀放入现有内部快照；普通聊天复用模型消息快照的内部元数据保存 Fastjson2 编解码的前缀，不交给提供方；节点随 `ReactFrame.messages` 使用同一个快照格式。不从公开聊天历史重建节点工具回执。

- [ ] 在 `AskUserBatchIT`、`WorkflowReactResumeTest`、`CheckpointJsonTest` 新增或修改用例：A 在问答前只执行一次；B 只能在回复后执行；下一问题有新 ID；订单式 ID 顺序不变；持久化失败不发布待答；B 已执行但下一次模型失败时，重试旧答复不会再次执行 B。用假写工具，不访问真实外部系统。
- [ ] 删除预扫和 `invokeAskUser` 旁路；初始批次和回复后后缀调用同一执行函数。捕获 `UserInputRequired` 后保存前缀和原批次再公布问题；回答补回原调用，原始范围和当前范围的交集限制后续调用。批次完整后才生成一条响应给模型。
- [ ] 领取答复时将已消费的问题绑定到当前 Run 并持久化，再执行后缀。在副作用开始后发生失败，除非仍能可靠证明未调用，不恢复旧待答以自动重试；结果未知停止。新的待答用新快照推进；不得回退到旧的已完成 checkpoint。保留所有已确认回执，不额外复制到回复 Run。对存储失败且没有进入副作用的范围拒绝路径保留原有安全归还能力。
- [ ] 显式运行 PostgreSQL 用例并核查实际执行数，运行普通回归；提交本任务。

## 任务 4：工作流接管、SSE 和历史一致

**文件：** `ReactLoop.java`、`ReactAgent.java`、`backend/app/src/main/java/com/dataagent/app/workflow/WorkflowChatRuntime.java`、`Saver.java`、`PostgresSaver.java`、`ConversationViewMapper.java`、`AgentEventTypeEnum.java`、`AgentRunHelper.java`、`frontend/src/{types.ts,stream.ts,conversation.ts,App.tsx}`。
**接口：** 沿用 `WorkflowStarter` 的当前 Run 绑定。后缀以显式 `skipped` 状态投影，SSE 用独立 `TOOL_SKIPPED` 事件，不伪造 `TOOL_STARTED` 或完成。持久化回执可用现有 `ToolResultPart.attributes` 的明确标记区分，模型反馈与用户成功状态分开。

- [ ] 改 `WorkflowReactResumeTest`：混合 `[A, startWorkFlow, B]`（另测回复后接管），断言 A 和启动各一次、B 为零、原 Run 不走普通聊天收尾。加绑定失败用例和 `AgentStreamingLifecycleTest` / `AssistantReply.test.tsx` 的实时与重载矩阵。
- [ ] 删除混合拒绝和删除整条助手批次的旧路径。运行时启动回调携带原批次和已完成回执，绑定、启动回执与后缀未执行记录同一事务落库，提交后发事件再驱动节点。跨回复仍按原调用 ID 关联；模型历史上的调用全部闭合。绑定失败不继续 B、不发启动成功。
- [ ] 验证前端工具状态可区分等待、失败和未执行。运行前后端回归，提交本任务。

## 验证与交付

- [ ] 每任务先红后绿。仓库根目录运行 `bash mvnw -B -pl backend/app -am -Dtest=DbtModelingWorkflowTest,AgentToolScopeTest,ToolInterceptorSemanticsTest,WorkflowReactResumeTest,AgentStreamingLifecycleTest,CheckpointJsonTest -Dsurefire.failIfNoSpecifiedTests=false test`。
- [ ] 单独运行 `bash mvnw -B -pl backend/app -am -Dtest=AskUserBatchIT,WorkflowCheckpointIT,DbtWorkflowIT -Dsurefire.failIfNoSpecifiedTests=false test`。检查 Surefire 的实际运行/跳过数；没有可用隔离 PostgreSQL 就明确记为未验证，不连接业务数据库。
- [ ] 完整回归：`bash mvnw -B test`，以及 `cd frontend && npm ci && npm test && npm run build`。验证无 `WaitKind`、无专用整批预判；`git diff --check` 并审查差异。
- [ ] 推送仅依据用户单独授权；核对原分支、已验证提交与远端 SHA，非强制更新。

## 实施记录

- 复用内部消息元数据和 Fastjson2 现有 JSONB 列，无新增数据库表或列。回复领取与关闭旧待答同事务；正常后缀继续使用领取前的断点。若回复 Run 失败而未生成新 checkpoint，旧待答不重新开放，未确认调用不自动重放。
- 工作流接管的绑定、启动与未执行回执一并提交；对应 SSE 在提交后发出。跨回复的工具回执通过原 Run 和助手序号关联，不重写原助手消息。
- PostgreSQL 验证在隔离的嵌入式 PostgreSQL 上运行，临时数据库夹具和依赖不进入提交；没有使用业务数据库。
