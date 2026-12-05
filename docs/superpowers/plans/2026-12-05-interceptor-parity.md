# 拦截器上下文与流式生命周期对齐

用户授权：修复上一轮审查的三项问题，再按 Spring AI Alibaba 2.1.0.1 对齐 context、工具异常返回语义及流式生命周期接口。

参考固定版本 `spring-ai-alibaba-agent-framework` 下的 `ReactAgent`、`AgentLlmNode`、`AgentToolNode`、`StreamingModelInterceptor` 和 `InterceptorChain`。

1. 用回归测试固定主请求/备用流选择、同名拦截器显式优先、SUCCESS 状态；修复实际订阅请求记录与模型/工具分别按名称合并。
2. ModelRequest.context 由工作状态与 config metadata 合并；ToolCallRequest.context 使用 metadata，另带类型化 ToolCallExecutionContext(config,state)。工具回调合并原工具上下文与请求上下文。
3. 普通工具异常在基础 handler 内转换为 error 响应，正常返回 success；ToolExecutionException 交给 Spring AI 的异常处理器。保持取消、中断和回执提交边界。
4. 增加 StreamingModelInterceptor 的订阅前、chunk、完成、错误回调；每次订阅隔离请求，按上游注册顺序处理 chunk；接入 Builder 和 Spring 配置。接入 Hook.getStreamingOutputFilters，配置过滤器时完整回复过滤后再发布 SSE。
5. 执行定向测试、全部 Test/IT 和独立复查，更新说明。

范围：保留现有运行循环及数据库；不扩展 Graph 跳转、动态路由或子 Agent。共享工作区原地修改，不提交，不替换正在运行的服务。子代理分别负责流式契约和工具契约，主代理负责 ReactAgent 装配与整体回归。

完成：三项问题、上下文、工具异常语义、流式接口、完整回复过滤器及 Spring 装配均已实现。工具 ToolExecutionException 的默认处理器结果按上游返回中性响应；Gitea 缺少分支的集成断言相应更新，同时保留错误码和分支说明验证。

验证：完整 Test/IT 共 107 项，0 失败、0 错误、0 跳过；独立复查无阻断问题，git diff --check 通过。新增回归包括主/备用流实际订阅、同名覆盖、context 优先级、SUCCESS/error/异常处理器、流式顺序/过滤/重试/取消、Spring Bean 接入和 Skill 状态隔离。
