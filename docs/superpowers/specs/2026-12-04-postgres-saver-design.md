# 框架 PostgresSaver 接入

使用者选择框架自带 `com.alibaba.cloud.ai.graph.checkpoint.savers.postgresql.PostgresSaver`，逐节点持久化，失败轮次保留中间检查点。按后续新增的占位 Bean，在 `AgentConfiguration.postgresSessionMemorySaver` 内初始化，AgentRuntime 接收框架实例。

## 方案

- 已选择：框架 PostgresSaver；节点检查点独立提交，会话回复继续在业务事务中提交。
- 未选择：基于现有 chat_session 的自定义 Saver；可保留整轮回滚，但不符合使用者选择。

## 约束与实现

- 按使用者后续要求升级到 Spring AI Alibaba 2.1.0.1，对齐 Spring AI 2.1.0、Spring Boot 4.2.0 和 MyBatis-Plus Boot 4 starter；Java 21 和现有数据库配置保持不变。
- 使用新版 Builder 的 datasource 入口，沿用 Spring DataSourceProperties 连接配置，存取逻辑全部由框架执行。
- 检查点连接独立于业务连接池，避免业务事务持有连接时占满池容量。
- 单例 Saver 禁用内存缓存，在 schema.sql 之后初始化；CREATE_IF_NOT_EXISTS 在启动时补齐新版检查点结构，后续轮次不再执行 DDL。
- schema.sql 幂等初始化旧版 GraphThread、GraphCheckpoint 基础结构并迁移旧 chat_session 检查点；已有框架检查点优先。
- 移除手工检查点序列化，只保留会话标题、活动时间及成功问答的业务事务。
- 不修改前端和工具业务规则；模型客户端适配 Spring AI 2.1 的 OpenAiChatOptions API，保持原有服务地址配置含义。
- Git 错误回执使用新版 JsonHelper 读取 Map，避免 Jackson 3 解析 Jackson 2 JsonNode 类型导致失败；工具业务规则不变。
- 中断后未配对的工具调用使用框架 PatchToolCallsInterceptor 补充取消回执；不自动重放工具。
- 超预算的单条问题在起始检查点保存前拒绝，防止阻塞后续对话。

## 验证

端到端验证回复完成前检查点可见、失败后检查点保留但没有成功问答、重启恢复、旧检查点迁移。升级验证包括非空旧表序列列迁移，以及用真实 1.1.2.2 序列化器生成的工具往返状态样本。现有测试继续验证流式输出、幂等、并发、工具和会话隔离。
