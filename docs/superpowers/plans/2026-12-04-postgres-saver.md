# PostgresSaver Implementation Plan

> **For agentic workers:** Use superpowers:executing-plans to implement this plan task-by-task.

**Goal:** 在 AgentConfiguration.postgresSessionMemorySaver 内初始化框架 PostgresSaver，实现逐节点 PostgreSQL 检查点保存及恢复。

**Architecture:** 框架 Saver 沿用 Spring DataSourceProperties 配置，单例禁用内存缓存并使用独立连接。SQL 初始化基础表和迁移旧状态，新版 Saver 补齐检查点结构，业务事务只保存已完成轮次与会话摘要。

**Tech Stack:** Java 21、Spring Boot 4.2.0、Spring AI 2.1.0、Spring AI Alibaba 2.1.0.1、PostgreSQL、Python unittest。

**Spec:** ../specs/2026-12-04-postgres-saver-design.md

## Global Constraints

- 使用框架原有保存逻辑，不增加自定义存储实现或依赖。
- 保持现有接口、连接配置、请求幂等与会话锁。
- 失败时保留节点检查点，不写入成功轮次。

## Review Focus

- 多次启动：建表、索引与迁移脚本可重复执行。
- 回复未完成：检查点已经独立提交。
- 模型失败：中间检查点保留，成功问答不增加。
- 旧会话升级：迁移后仍可从状态中回答之前保存的信息。
- 上下文恢复：重启后恢复正确会话，压缩与工具消息完整。

## Task 1: 接入与迁移

**Files:** AgentConfiguration.java、AgentRuntime.java、ChatService.java、HistoryCompressionHook.java、ChatStore.java、schema.sql、tests/test_chat.py、README.md。

- [x] 增加 `test_postgres_saver_persists_nodes_and_migrates_legacy_checkpoint`，在模型完成前查询 PostgreSQL，并验证失败、重启与迁移。
- [x] 运行新增测试，确认旧实现缺少框架表。
- [x] 在 AgentConfiguration 的 Bean 初始化框架 Saver，透传 DataSource，移除旧的检查点返回与手工写入。
- [x] 增加框架 DDL 与旧状态迁移 SQL；标题以已有问答判断是否首次提交。
- [x] 更新运行和持久化说明。
- [x] `mvn -f backend/pom.xml -B package` 构建成功。
- [x] 运行完整端到端测试并处理相关失败；`test_memory_survives_restart` 因既有 memory 工具缺失失败，已在 HEAD 原始版本复现，保持原有代码不变。
- [x] 最终复跑其余 7 项端到端测试，全部通过。
- [x] 检查差异，只保留与该机制有关的修改。

## 审查与验证记录

- 独立审查发现连接池耗尽、中断工具调用未配对和超预算问题污染检查点三项问题。
- 三项均先用端到端测试复现，再修复：独立检查点连接、框架 PatchToolCallsInterceptor 和图启动前的输入预算校验。
- 旧数据迁移对齐框架的无换行 Base64 与 `application/json` 序列化标记。
- 最终命令（tests 目录）：`python -B -m unittest test_chat test_data_tools.DataToolTest.test_discover_branches_without_selecting_a_branch test_data_tools.DataToolTest.test_git_tools_pin_one_commit_per_turn`，7 项通过。
- 全套与原始 HEAD 的 memory 单项均在测试模型中触发工具不存在断言并超时；属于本任务之前已存在的失败。

## 后续版本升级

- [x] 根据使用者指定升级 Alibaba 至 2.1.0.1，Spring AI 和 Spring Boot 对齐官方依赖基线。
- [x] 清理编译后复现旧模型客户端、DataSourceProperties 包名及 Saver 构造器的不兼容，完成对应迁移。
- [x] 新版直接使用 Builder.datasource，启动时执行表结构升级；新增测试先复现 prototype 延迟初始化问题，再切换为依赖数据库初始化的单例并禁用缓存。
- [x] 生成真实 1.1.2.2 序列化状态样本，验证旧工具调用和回执能恢复到新版模型请求。
- [x] 完整回归发现 Git 错误回执使用旧 JsonNode 与新版 JSON 工具不兼容，复现后改为新版 JsonHelper 读取 Map。
- [x] 完整回归与最终依赖、打包产物核对。

升级后的根目录 `mvn -B package` 成功。最终复跑全部 6 项聊天测试及 2 项 Git 测试，8 项通过，包含旧检查点格式、非空旧表升级、工具中断、流式、预算和会话隔离。全套测试中的 memory 工具缺失问题仍为升级前已确认的既有失败。依赖树与打包 JAR 的 Alibaba framework/core 均为 2.1.0.1，Spring AI 均为 2.1.0。
