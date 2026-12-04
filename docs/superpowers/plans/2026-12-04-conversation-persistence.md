# 对话持久化实施计划

> **For agentic workers:** 使用 superpowers:executing-plans，逐项执行并验证。

**目标：** 同一 PostgreSQL 库上重启应用后，页面能读取同一会话并继续提问，不重放工具。
**实现：** 原应用依赖 `backend/persistence`，模块提供事务化 `ConversationStore`；应用实现模型上下文和页面快照映射。
**技术：** Java 17、Spring Boot 4、MyBatis-Plus、PostgreSQL、React。
**设计：** [对话持久化与重启恢复](../specs/2026-12-04-conversation-persistence-design.md)。

- [x] 加入 HTTP 恢复契约测试，先验证旧应用没有 GET 历史入口。
- [x] 建立 Maven 模块、三表 SQL、Mapper 和事务存储。验证消息唯一键、单活动 Run、终态提交和清空。
- [x] 将 Agent 的会话执行接到存储，工具结果逐条保存；用真实 PostgreSQL 验证重启后的 HTTP 快照、续聊和中断。
- [x] 前端读取最近会话及选择后的快照，保留现有 SSE reducer；测试读取失败不冒充空历史、迟到快照不覆盖活动流。
- [x] 运行 Maven 全量测试、TypeScript 测试及 Vite 构建；更新启动和数据配置文档，不提交或推送。

## 验证结果

- 旧版本的历史 GET 返回 405，接通后返回已保存的正文及工具结果。
- Maven verify 通过 41 项测试并生成应用 JAR；使用真实 PostgreSQL 启停两次 Spring Boot 应用，第二次读取原会话，用旧工具结果继续提问且没有重试工具。模拟中断的工具结果保持未确认，终态写库失败不对外发送成功事件。
- 前端 22 项测试通过，Vite 构建成功。未连接用户的数据库或真实模型。
