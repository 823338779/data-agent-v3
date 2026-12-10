# Java 命名统一实施结果

日期：2026-12-10。执行方式：本会话顺序执行。分支：`codex/java-naming-unification`，起点：`c6d2149`。

本轮按[命名审查](../specs/2026-12-10-java-naming-review-design.md)和[实施计划](2026-12-10-java-naming-unification.md)统一类型、record 组件、字段、参数和局部变量。详细的 83 项状态已回填计划覆盖表。

## 完成范围

| 类别 | 结果 |
|---|---|
| 已完成 | T01—T26；V01—V17、V20—V57 的主项（V53 保留一项轻微命名待办）；V18/V19 的内部变量、ModelApiProtocol 和 ChatConfigResponse 属性 |
| 被前置工作替代 | 无。WorkflowPausedException、ReactLoopOutcome、LegacyToolBatchMetadata 仍保留原结构并完成改名 |
| 按设计暂缓 | ChatProperties.provider/model/maxIterations/providers、ModelEndpoint.model、SummaryModelProperties.provider/model/maxTokens 保持原绑定属性名；没有增加可写别名 |

代表性变化：ConversationStore 表达会话存储职责；表级服务统一 PersistenceService；工具输入统一 Arguments；WorkflowReactState、WorkflowUserAnswer、ToolBatchOrigin 明确状态含义；Git 字符限制与字节限制分别命名；实体属性使用明确领域名称并显式映射旧 SQL 列。

## 提交

| 提交 | 内容 |
|---|---|
| ee84412 | 独立前置修复：对齐五处原有编译不一致 |
| 5343b95 | 会话存储、持久层服务和异常名称 |
| 6a39ddd | 恢复状态与旧 JSON 编解码 |
| dae4cf3 | Runtime 和工作流名称 |
| 6e7f8c6 | Git 状态、工具参数和大小单位 |
| 641e04c | 实体属性和旧数据库列映射 |
| 89f2637 | 其他工具参数、依赖字段和 schema 契约 |
| 8d722e9 | API、账号、配置、视图与最终命名核对 |
| 1a42c31 | 修复审查发现的待答字段遮蔽与批次领取迁移残留 |

## 验证

- 改名阶段全量 `mvnw.cmd -q clean test` 通过；独立审查修复后执行 `mvnw.cmd -q test -Dnaming.db.tests=true`，最终 **37 个测试全部通过，0 失败、0 错误、0 跳过**（32 个常规测试、5 个真实数据库测试）。
- 显式启用 `naming.db.tests=true` 后，5 个数据库集成测试实际通过。使用本次创建的 PostgreSQL 17 临时容器和随机 schema，未连接项目的真实数据库。
- 契约覆盖：旧快照 JSON、null 工具范围、错误回执和来源信息；公开 JSON 的完整键集合；18 个工具的注册名/属性名/必填字段；嵌套 provider 与 summary 配置绑定；跨 Run 回执匹配；中文、代理对和 UTF-8 限制；MyBatis 字段映射、软删除、账号隔离和 Memory upsert。
- 前端、Flyway、工具静态 schema、生产依赖及版本没有变更。app/tool 仅新增 test scope 的 JUnit 依赖。
- Java 中没有 `var` 变量声明；`git diff --check` 通过。
- 未调用真实模型、Gitea 或指标平台；上述测试不代表这些外部系统的端到端验证。

## 执行决策

1. 在配置的 Codex worktrees 目录创建隔离工作区，避免影响原工作区及其未完成文档。代价：成果需单独合并，原工作区不会自动呈现代码改动。
2. 独立修复五处原有编译不一致后再开始重命名，沿用当前恢复接口并保留旧 metadata key。风险：前置修复涉及运行时调用；已与命名提交分离，便于独立审阅。
3. 集成测试使用 PostgreSQL 17，因为原有 V26 的 SET EXPRESSION 语法被 PostgreSQL 16 拒绝。代价：本轮没有验证 PostgreSQL 16，未调整迁移脚本。

## 独立审查

由一个全新上下文审查者检查 `c6d2149..8d722e9`。发现两项阻断和一项轻微问题：

1. `WorkflowNodeContext.askHuman` 参数遮蔽字段。新增 `humanQuestionSurvivesPauseAndIsClearedAfterConsumption`，先观察首次暂停问题为空的失败，再修复形参与字段区分；同时验证恢复后清除问题及再次等待。
2. `PostgresConversationStore.begin` 仍从已被迁移清理的旧 metadata 读取回执和来源。这是原有状态迁移残留，前置编译修复尚未涵盖其行为。新增两个真实 PostgreSQL 用例，先分别复现批次前缀不匹配、空 Run 查询产生空行，再改为读取 PendingToolBatch 并写回校正序号。覆盖原错误回执、答复和未执行尾部回执，以及连续两次跨 Run 领取。
3. 轻微项暂缓：`GiteaClient.file` 的 `encodedBranchName` 实际保存文件路径，后续宜改为 `encodedFilePath`，不影响行为。本轮不将此项宣称已调整。

修复按一次整批执行，以失败转通过的测试和完整测试套件验证，没有再次派发审查者。

审查期间另作决策：

4. 补齐前置 PendingToolBatch 领取迁移，避免已受理的普通聊天和节点答复无法恢复。代价：超出纯改名的行为修复，单独提交并通过真实事务测试验证。
5. 保留 V18/V19 的配置绑定字段。代价：这些内部名字暂时没有全部统一。
6. 历史规格保留原文件路径作为基线定位。代价：重命名后部分历史链接无法直接跳转。
7. 审查后再补写实施结果。代价：交付文档依赖最终修复与验证完成；现已补齐。

## 工作区与集成状态

已按用户指示将 `codex/java-naming-unification` 快进合并回本地 `runtime-impl`（`c6d2149` → `6ec5a32`），代码位于 `E:\IdeaProjects\agent-root\agent`。未推送远端。

原工作区的运行时简化文档保持原暂存/未跟踪状态；未将其纳入本轮提交。

临时资源：测试用 PostgreSQL 容器已停止。本轮执行草稿目录的递归清理命令被自动审批以 blocked by policy 拒绝，故保留 .superpowers/sdd/2026-12-10-java-naming-unification/（Git 忽略目录）；未改用其他方式删除。

合并后验证：在主工作区执行 `mvnw.cmd -q test -Dnaming.db.tests=true`，当前源码对应的 11 份新测试报告合计 37 个测试全部通过，0 失败、0 错误、0 跳过。旧报告不计入本轮统计。`clean test` 的 clean 阶段因旧应用 JAR 被运行进程占用而失败，未停止该应用。临时测试容器已停止。

原未跟踪的命名计划已原样备份至 `.git/codex-backups/java-naming-merge-6f075240c8624364bf1593d26e0940f6/2026-12-10-java-naming-unification.original.md`；其他运行时简化文档的暂存/未跟踪状态保持不变。原命名分支与工作树暂留，未绕过前次目录清理拒绝。
