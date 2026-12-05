# Agent 扩展机制对齐 Alibaba 2.1.0.1

用户要求：现有 Agent 的 interceptor、hook 统一为 Alibaba 框架口径。

参考固定版本的 `hook`、`interceptor` 源码：
https://github.com/alibaba/spring-ai-alibaba/tree/v2.1.0.1/spring-ai-alibaba-agent-framework/src/main/java/com/alibaba/cloud/ai/graph/agent

保持现有 React 循环、SSE、PostgresSaver 和工具回执提交边界。实现当前运行时需要的契约，不引入 Graph 跳转、动态模型路由、子 Agent 等新能力。共享组件不保存某个运行的 Agent 引用，身份通过 RunnableConfig 和 request.context 传递。

1. 建立具名 Hook、AgentHook、ModelHook、HookPosition/HookPositions；建立具名 Model/ToolInterceptor 的 request + handler 环绕链和请求响应对象。
   - 验证前后嵌套顺序、短路、请求/响应修改与流式响应。
2. ReactAgent 使用 hooks/interceptors 统一装配；before 正序、after 逆序；摘要迁为 ModelHook，SkillsInterceptor 仅改当前 ModelRequest 的 systemMessage；工具链位于回执提交之前。
   - 验证每轮 Hook 次数、状态更新、工具错误及回执、Skill 不进入 checkpoint。
   - 摘要按 beforeModel 时的会话消息和工具定义估算；不再为了估算执行拦截链。临时技能目录不触发摘要，也不进入摘要输入。
3. 迁移 Spring 装配及现有测试，补充回归，执行全部 Test/IT 并独立审查。
   - 验证并发、取消、恢复、摘要和工具的原有行为。

执行记录：现有工作区已有本会话及用户改动，原地修改，不提交、不清理无关文件。接口契约交由独立子代理实现；主代理负责运行时接入及整体验证。

完成记录：以上三步已完成。独立审查发现并修复了拦截器内取消后仍可重试工具、afterModel 追加指令拆散工具调用与回执两项问题。回归覆盖 Hook 顺序与状态、拦截链短路/重试/流式改写、取消、工具配对及摘要。

验证：`mvn -q -pl backend/app -am test '-Dtest=*Test,*IT' '-Dsurefire.failIfNoSpecifiedTests=false'`，85 项测试，0 失败、0 错误、0 跳过；最终 `test-compile` 和 `git diff --check` 通过。未启动或替换用户正在运行的服务。
