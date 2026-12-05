# SkillsInterceptor 实施计划

> 使用 writing-plans、executing-plans 和 test-driven-development 在当前工作区实施。用户明确要求将目录注入改为每次模型调用时执行，不写入会话消息。保留未提交改动，不提交或推送。

**Goal:** 模型请求按需从 Registry 获取技能目录，会话状态和 checkpoint 只保存原始消息及真实工具回执。

**Architecture:** 增加只转换 Prompt 的 ModelInterceptor 接口；SkillsInterceptor 每次转换请求时获取元数据，并增强请求中的系统指令。ReactAgent 分开原始会话 Prompt 和模型 Prompt，工具执行继续使用原始会话。摘要使用同一请求转换链估算 token，但仅压缩原始历史。

**Tech Stack:** Java 17、Spring AI 2.1.0、Spring 组件扫描、JUnit 5。

**Spec:** 用户本轮要求；参考已核对的 Alibaba v2.1.0.1 SkillsInterceptor.interceptModel 的 listAll → enhanceSystemMessage → modified request 流程。

## Global Constraints

- 不改变 Registry 的目录配置、扫描时机或 read_skill 工具协议。
- 拦截器不缓存技能清单，不修改传入的消息、选项、会话状态。
- 普通系统指令、摘要、工具结果及元数据必须保留。
- 旧版 skillCatalog 系统消息在复制历史时移除；新的目录不再使用持久化标记。
- 不新增热加载、技能搜索或脚本执行。

## Review Focus

- 工具轮次回填历史不得带回临时增强的系统消息。
- 首轮直接回答、工具多轮及恢复 checkpoint 均不保存目录。
- 每次转换重新读取 Registry，空目录不增强，摘要不能作为主要系统指令被修改。
- 摘要估算包含目录，但摘要结果和提取事实的模型请求不包含目录。
- 旧 checkpoint 目录被移除，不影响原始系统指令和其他状态。

## Tasks

- [x] 1. 加强 ChatSkillsIntegrationTest 的 checkpoint 断言，先复现当前目录被持久化。
- [x] 2. 用 SkillsInterceptor 替换 SkillsAgentHook；接入请求转换链、摘要估算和旧消息清理，替换 Hook 测试为拦截器测试。
- [x] 3. 更新使用文档，执行完整后端测试及独立只读审查。

**Verification:** `mvn -q -pl backend/app -am test '-Dtest=*Test,*IT' '-Dsurefire.failIfNoSpecifiedTests=false'` 和 `git diff --check`。

## Execution notes

- checkpoint 回归断言先失败，确认旧 Hook 将 skillCatalog=true 系统消息保存到状态；新请求链使该用例通过。
- SkillsInterceptor 单测覆盖逐次获取变更后的 Registry 列表、空目录、保留原始消息/选项/系统元数据及摘要不被误当作主系统指令。
- 集成测试同时验证目录不会进入工具轮次回填、连续提问与独立会话的 checkpoint；摘要模型输入不包含目录，估算仍包含目录体积。
- 旧 checkpoint 标记在历史复制时移除，不增加迁移表或新的 Hook。
- `mvn clean` 因正在使用的 app JAR 失败；未停止运行服务，仅移除已删除 Hook 的旧 class 与旧报告，随后 Maven 编译和全量测试成功。
- 全量后端测试首轮 69 项通过，含 PostgreSQL 容器集成测试；独立只读审查无 Critical/Important，提出短历史应提前跳过估算，已将条数判断移到条件首位。
- 摘要估算和实际请求共用无副作用的请求转换链；有可压缩历史时，估算也会读取 Registry。Registry 仍在启动时扫描文件，不新增热加载。
- 最终完整回归退出码 0：69 项测试，0 失败、0 错误、0 跳过，包含 PostgreSQL 容器测试；git diff --check 通过。未调用真实 LLM，未重启用户正在运行的服务。
