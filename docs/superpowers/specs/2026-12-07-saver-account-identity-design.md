# Saver 显式接收账号身份

状态：待确认。已选方案 A：每次发起 Run 时传入身份。

## 目标与边界

删除 `PostgresSaver.UserSaver` 和 `forUser(...)`，把账号身份作为 `Saver` 每个会话读写方法的第一个参数。HTTP 请求、SSE、数据库表、检查点格式和事务边界不变。本次只改身份传递方式，不改账号权限模型、平台账号绑定或单个 ReactAgent 实例只受理一次提问的约束。

## 方案选择

- A（已选）：`ReactAgent.stream(identity, ...)` 显式接收本次 Run 的身份，所有后续读写沿用同一个不可变对象。调用处可以直接看出身份来自哪里。
- B（未选）：构建 ReactAgent 时绑定身份，再传给 Saver。对现有构建器改动更小，但把每次请求的账号留在 Agent 构造参数中，与本次希望显式表达的调用边界不一致。

## 接口与执行

1. 在 `backend/model` 定义不可变的 `AccountIdentity(UUID userId)`，拒绝空用户 ID。由 `ChatController` 从已认证的 `AccountPrincipal` 构造。首版只含对话存储实际需要的本地账号 ID；不放用户名、密码、Token、平台身份或工作流状态。HTTP 请求体不接受该对象。
2. `ChatService` 把它传给 `ReactAgent.stream`；历史列表、查看会话和删除会话则由 `ChatService` 直接传给 Saver。ReactAgent 不再在 Builder 接收账号 ID，用本次 Run 的身份向下调用工作流；现有工作流和底层 Mapper 可继续接收由该对象取出的 UUID。后台执行、工具回执和取消收尾显式沿用同一个身份，不从请求线程、可变共享字段或模型输入取身份。
3. `Saver` 的 `begin`、`appendAssistant`、`appendToolResult`、`finishCompleted`、`finishIncomplete`、`recent`、`snapshot`、`clear` 都以身份为第一参数。把 `workflowRegistered` 作为独立的服务端参数传给 `begin` 和 `snapshot`，保留当前无业务工作流时的恢复和过期反馈语义。冷启动的全局 `interruptActive()` 从 `Saver` 移出，保留在应用启动调用的持久化服务上，不传空值或伪造账号。
4. 让 Spring 管理的 `PostgresSaver` 直接实现 `Saver`；每次短事务都从注入的代理进入，移除自注入。内部由 `identity.userId()` 进入现有归属检查及读写。最终回答、检查点和成功终态仍在同一个事务提交；模型和工具调用不持有事务。

## 验证

- 两个账号使用同一个 Saver，验证历史列表、会话快照、运行读写和删除仍按归属隔离。
- 同一 Run 的普通完成、工具回执、订阅前取消和执行中取消均使用入口传入的身份；校验 HTTP 登录态仍是唯一身份来源。
- 验证无工作流、过期反馈、冷启动中断登记以及最终提交失败回滚保持原行为。不新增迁移，也不修改现有历史数据。
