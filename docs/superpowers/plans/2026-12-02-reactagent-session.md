# ReactAgent 会话运行时实施计划

执行时使用 superpowers:executing-plans 或 superpowers:subagent-driven-development，按下列验收条件推进。

**目标**　从会话 HTTP 入口到模型、工具、技能、检查点和界面回放接通同一个 ReactAgent 生命周期。

**架构**　使用 sessionId 标识图线程。图保存会话绑定与推理消息；产品事务管理收件、运行归属、副作用回执及最后成功检查点引用。

**技术栈**　Java 21、Spring AI Alibaba 2.1.0.1、PostgreSQL、Spring Security、MyBatis-Plus。

**设计依据**　[ReactAgent 会话运行时](../specs/2026-12-02-reactagent-session-design.md)

## 约束与评审重点

直接在 data-agent 工作区实施，保留已有改动。旧会话无需迁移。保持流式输出、模型请求预算、消息压缩、资产证据校验和单用户认证。验证跨环境交错执行、首轮失败、工具副作用完成后进程退出、补充与完成竞争、过期租约迟到提交五种边界。

## 1. 会话身份与检查点发布

- [ ] 在 SessionStoreIntegrationTest 和 ClusterSessionIntegrationTest 增加检查点隔离用例。先验证现实现无法定位指定的已发布检查点。
- [ ] 修改 SessionController、ModelingSessionService、SessionStore、PostgresSessionStore、SessionEntity 和 schema-postgresql.sql。创建时持久化账号主键、登录名快照、显式模式和会话绑定；列表、详情、补充和开始运行均按账号主键限定。关联图状态的新结构与旧会话隔离。
- [ ] 在 agent-runtime 配置 PostgresSaver。以固定 sessionId 做集成测试，写入初始、成功、未发布三个状态；重新创建 saver 后，从指定已发布状态追加消息。检查原始成功状态仍可读取。首轮失败时从初始绑定开始。
- [ ] 扩展最终回复提交事务，校验活动 runId、租约和待处理补充，原子更新产品回放和检查点引用。验证失败轮、过期实例均不能推进引用。

## 2. 模型节点和生命周期

- [ ] 在 AgentRunnerTest 增加两轮调用，断言第二轮收到图保存的第一轮消息；两环境交错调用时 state 归属互不影响。
- [ ] 修改 AgentRunner 和 ConversationContextService。以 AgentHook 校验运行和收集结束状态；以 ModelHook 消费补充、写入完整助手消息。模型适配器转换框架实际传入的 prompt，保留工具 ID、可见正文、推理续传信息和 token 用量。
- [ ] 将压缩与记忆注入限制在单次模型请求视图。用已有上下文、空答、重试和补充测试检查限额、失败正文和资产失效后的行为。
- [ ] 验证图结束后才发布检查点；补充在提交时到达则从本轮候选状态继续，初始提问只出现一次，最终 SSE 只发一次。

## 3. 工具与技能

- [ ] 在 AgentRunnerTest 和 ModelingConversationIntegrationTest 验证框架声明的工具、read_skill 的真实结果及模型随后收到的回执。对问答会话主动请求建模写工具，应拒绝且不产生副作用。
- [ ] 将 ToolRegistry 的业务工具声明转换为模式限定的 ToolCallback；ToolExecution 保留租约、幂等和事务。ToolInterceptor 调用下一处理器，从框架传递的 state 获取身份、环境与会话绑定。
- [ ] 注册 ClasspathSkillRegistry 和 SkillsAgentHook，移除手工技能目录提示和旧加载工具。同步更新引用旧工具名称的内置技能及测试，保留技能内容和权限断言。
- [ ] 验证回执已写入但图失败时，可回看工具结果，后续运行也不会因恢复而再次执行 Git 写入。

## 4. 端到端验证与提交

- [ ] 在 SessionHttpIntegrationTest 覆盖创建、运行、刷新回放、应用实例重建与追问；检查未认证访问及不同账号主键的隔离。验证全新数据库与保留非会话数据的启动。
- [ ] 在产品 README 更新运行时及会话持久化说明。先运行改动模块的定向测试，再在产品目录运行 mvn clean verify，核对 PostgreSQL 用例实际执行数。
- [ ] 分别检查根仓库与 data-agent 的差异、暂存区和测试结果，按工作区规则仅提交本计划改动。
