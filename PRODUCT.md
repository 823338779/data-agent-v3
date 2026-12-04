# Product

<!-- impeccable:product-schema 1 -->

## Platform

web

## Stack

后端使用 Maven、Spring Boot 和 Spring AI，应用入口位于 `backend/app`。React 前端位于 `frontend`，采用 TypeScript 与 Vite。

## Product Purpose

为本地 ReAct Agent 提供基础对话界面与 API，实时看到回答增量和实际工具调用过程。

## Operating Context

本地开发、前后端分别启动。只连接真实模型；用户已明确拒绝演示模式。未配置时应清晰提示如何连接模型，不生成假回复或假执行记录。

## Capabilities and Constraints

- 基础多轮对话、流式回答、会话隔离及新建会话。
- 工具调用放在对话消息中，按需展开查看参数与结果。
- 保留本地 ReAct 循环，不引入 Alibaba Agent/Graph 框架。
- 模型凭据仅由服务端环境变量提供，不返回浏览器。
- 会话和工具结果持久化到 PostgreSQL，重启后可以继续；不增加登录、文件上传或联网搜索。

## Product Principles

- 真实状态优先；配置缺失、执行中、失败和中断都应可识别。
- 对话为主，执行细节按需展开。
- 界面只暴露可以实际完成的操作。

## Open Decisions

面向开发与本地联调是本次实现假设；没有已确认的品牌资产或视觉规范。
