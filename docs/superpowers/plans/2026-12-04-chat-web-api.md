# React 对话页面与 API Implementation Plan

> **For agentic workers:** 使用 superpowers:executing-plans 推进后端；在固定 API 契约后，按 dispatching-parallel-agents 分离前端实现与后端文件所有权；最终独立审查。

**Goal:** 将现有服务端迁移到 backend Maven 模块，独立 React 前端实现基础对话、增量回复和内联工具调用展示。

**Architecture:** 根 POM 聚合 backend；frontend 使用 React、TypeScript、Vite，并通过开发代理访问 Spring MVC JSON/SSE API。本地 Agent 直接消费 ChatModel.stream，逐轮聚合完整消息后执行工具。

**Tech Stack:** Java 17、Spring Boot 4.2.0、Spring AI 2.1.0、React、TypeScript、Vite。

**Spec:** PRODUCT.md、DESIGN.md 与 ../specs/2026-12-04-chat-api-contract.md。

## Global Constraints

- 只接真实模型；未配置时显示提示，生产代码不包含演示模型。
- 工具调用在对话消息内展开；不增加框架运行时或无关业务。
- 模型凭据仅在服务端环境变量配置，API 错误不泄露密钥或堆栈。
- 保留既有 23 项测试；Git 无提交，不初始化、暂存或提交。

## Review Focus

- 上游文本未结束时，下游已收到增量；工具参数在完整聚合、停止原因校验后才执行。
- 同步和流式路径保留会话隔离、错误状态与轮次限制。
- 无配置时 503，非法输入 400；流开始后的错误必须用终止事件说明。
- 前端处理 UTF-8/分帧、断流、中断、工具事件和安全文本渲染。
- 桌面及移动端可操作，无假聊天、假工具或不可用装饰按钮。

## Tasks

- [x] 迁移 backend 模块，根 Maven 构建保持全部既有测试通过。
- [x] 先写流式及 API 行为测试，再实现真实模型接入、SSE 和工具事件。
- [x] 独立 frontend 实现 React UI、SSE 客户端及必要状态/解析测试。
- [x] Maven clean verify、前端 test/build、真实浏览器桌面与移动端联调。
- [x] 更新启动文档和配置示例，独立只读审查并处理正确性问题。

## 验证记录

- 搬迁后原有 23 项测试全部通过；本次新增模型流式行为与 HTTP API 测试，最终 JDK 17.0.19 下根 `mvnw.cmd clean verify` 共 39 项通过，失败 0、错误 0、跳过 0，并生成 backend 可执行 JAR。
- React 前端最终 `npm test` 3 个文件、19 项通过；`npm run build` 的 TypeScript 检查及 Vite 生产构建通过，包含实际 favicon 资源。
- HTTP 协议集成真实经过 Spring AI OpenAI 适配器，验证碎片化工具参数、真实计算结果、记忆清理、400/503/502 与 SSE 错误终止。协议替身仅在测试中启动。
- 模型专用 options 类型必须保留；错误响应在 Accept:text/event-stream 时也需显式 application/json。两项均由实际协议/HTTP 测试发现并验证。
- 独立审查发现的 HTTP 背压饥饿已先通过暂停上游的逐行 HTTP 测试复现，再改为 subscribeOn(..., false) 后通过；确认客户端在模型尚未完成时已收到 TEXT_DELTA。
- 独立审查发现的旧 isThought 标记泄露已先复现，再在聚合前转为独立 ReasoningPart；Boolean、字符串大小写标记均不进入公开增量或完成事件。
- 前端跨轮复用工具 ID 与注入模型无名称的两项回归，均先红后绿；工具使用 iteration + id 配对，模型名为空时显示已配置回退文案。
- Chrome 在桌面 1440×1000 与移动 390×844 完成配置缺失、消息发送、Shift+Enter 换行、两轮工具详情、停止生成检查；移动 viewport 与页面宽度均为 390，无横向溢出。
- 移动侧栏可见性 transition 导致焦点失败的问题，在浏览器中先复现；移除 visibility 过渡后，打开焦点在关闭按钮，Escape 关闭后焦点回到菜单按钮，main.inert 恢复 false。
- 浏览器聊天状态使用隔离的协议验收响应，保存在被忽略的 output/playwright；不进入生产代码或前端构建。外部真实模型未配置，未声称完成真实供应商联网验证。
- Impeccable 机械检查仅发现未实际加载的 Inter 字体声明，已移除；桌面/移动布局按两轮批量截图检查，未继续无目标打磨。
- 本次未初始化、暂存、提交 Git，也未写入模型凭据或发布外部网站。
