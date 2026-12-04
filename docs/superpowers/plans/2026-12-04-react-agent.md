# 本地 ReAct Agent Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: 使用 superpowers:executing-plans，在当前会话按复选框执行。

**Goal:** 在当前工程实现用户选定的 ReAct 核心循环、工具调用、会话记忆与执行状态。

**Architecture:** 直接使用 Spring AI ChatModel 和 ToolCallback；本地控制消息循环，使用实例内会话记忆和明确的停止状态。

**Tech Stack:** Java 17、Maven、Spring Boot 4.2.0、Spring AI 2.1.0、JUnit Jupiter。

**Spec:** ../specs/2026-12-04-react-agent-design.md

## Global Constraints

- 不引入 Spring AI Alibaba 或 Graph，不改变现有依赖版本，不绑定模型供应商。
- 保留当前工程文件；本地 Git 尚无提交，无法从已有提交创建隔离 worktree，本次不初始化、暂存或提交 Git。
- 第一版只覆盖用户选定的核心范围；新增代码按既有包名前缀和 Alibaba Java 规范组织。

## Review Focus

- 消息中的工具调用与结果逐一配对，多工具依赖在下一轮可见。
- 工具错误回填，模型失败保留已执行工具的记录，上限不返回伪造答案。
- 相同会话不丢更新，不同会话可并发，清理历史后不带入旧内容。
- 直接使用 ChatModel，避免框架自动循环绕过本地迭代限制。
- 本地构建不需要网络模型或密钥，文档明确真实模型接入边界。

## Task 1: 先固定行为，再实现本地运行时

**Files:** 新增 agent/ReactAgent.java、AgentExecutionResult.java、AgentStatusEnum.java、AgentExecutionException.java 及 agent/ReactAgentTest.java。

**Interfaces:** 以设计文档的 builder、call、invoke、clearMemory 接口为准。

- [x] 先写行为测试并运行，确认因本地 Agent 尚未实现而失败。
- [x] 实现循环、错误回填、状态与内存会话，使行为测试通过。
- [x] 使用 JDK 17 运行全量测试和打包，检查依赖未增加 Agent 框架。

## Task 2: 使用说明与最终审查

**Files:** 更新 README.md 和当前计划的验证记录。

**Interfaces:** 展示真实 ChatModel 注入与 ToolCallback 注册方式。

- [x] 写清使用示例、迭代上限、会话记忆、错误语义和首版边界。
- [x] 独立只读审查实现和测试，修复影响正确性的问题，记录最终结果。

## 执行记录

- RED：先添加 Agent 行为测试，首次因缺少本地运行时类型编译失败；实现后，工具回调注册与错误标记复制的回归测试确实失败。
- 修正原生 ToolCallback 注册；随后修正 Spring AI 2.1.0 的 Prompt.copy 工具结果信息丢失问题，本地逐类型复制保留 ToolResultPart。
- GREEN：JDK 17.0.19 下最终全量测试 23 项通过（22 项 Agent 行为测试 + 1 项应用上下文测试），失败 0、错误 0、跳过 0。
- `mvnw.cmd -B -ntp clean verify` 成功，可执行 JAR 包含全部本地 Agent 类；POM 未增加依赖，产物不包含 Alibaba 或 Graph 框架。
- 文档提供 ChatModel 接入、注解工具、call/invoke、sessionId 与 clearMemory 示例；尚未连接真实模型，不声称已验证真实模型的工具选择效果。
- 独立审查指出截断响应可能被误判完成：新增文本和工具批次的 TRUNCATED/FILTERED 共 4 项回归用例，先确认全部失败，再在接受消息前检查停止原因；最终全量构建通过。
- 加强同会话并发测试：第二个线程确认发起调用后，第一轮未结束时其 Future 必须仍被阻塞；临时移除会话锁时测试按预期失败，恢复锁后通过。变异验证首次因替换为条件块导致编译失败，已还原并改为无条件块重新验证，未将编译失败算作行为验证。
- 本轮审查发现的问题均已处理；实际供应商联网效果仍由后续配置模型后验收。
