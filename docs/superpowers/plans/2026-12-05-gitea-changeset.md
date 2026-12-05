# Gitea 修改集实施计划

> 执行方式：使用 executing-plans 在当前会话实施；用户已批准设计及实施。

**Goal:** Agent 跨轮修改 UTF-8 文本文件，最终一次提交到用户指定的 Gitea 已有分支。

**Architecture:** 每个会话保存一个当前修改集；基础快照叠加草稿供查询工具使用。修改集独立于聊天 checkpoint 持久化。批量提交具有 DRAFT、SUBMITTING、COMMITTED 三种状态，结果不明时只查询确认。

**Tech Stack:** Java 17、Spring AI ToolCallback、MyBatis-Plus、PostgreSQL 关系表、Gitea REST。

**Spec:** 本聊天中用户批准的设计：五个工具 begin_edit/edit/diff/commit/discard；直接提交已有分支；不添加编译测试、PR、自动分支或审批能力。

## Global Constraints

- 保持现有项目风格，逻辑直接，不改运行时循环。
- 编辑操作只支持 create / replace / delete；replace 必须唯一匹配。
- 一次会话一个修改集，sessionId 来自 ToolContext。
- 提交只允许现有分支；不 force push，不自动重试不确定写入。

## Review Focus

- 跨轮与重启后能恢复草稿，其他会话不能读取草稿。
- 草稿新增目录、删除文件在 list/read/search 中一致。
- CRLF、空文件、删除后重建及撤销回原文正确保留。
- HTTP 失败与远端成功后本地回执失败不会导致重复提交。
- 被修改文件冲突保留草稿，其他文件的远端提交保留。

## Tasks

- [x] 1. 新增修改集模型与存储：model/git/GitChangeSet，persistence Entity/Mapper/Store 与 V11 迁移；测试跨实例加载和状态保存。
- [x] 2. 新增 GitChangeSetService、草稿 Snapshot 和五个工具；测试真实工具输入、替换失败、跨轮 list/read/search/diff/discard。
- [x] 3. GiteaClient 批量提交与提交记录核对；测试本地 HTTP 服务端接收的提交数据、冲突和结果不明恢复。
- [x] 4. 接入 ChatService/ChatConfiguration，更新工具注册断言，运行后端测试及独立审查。

**Verification:** `mvn -pl backend/app -am test`；数据库集成测试使用 Testcontainers，若环境无 Docker 则记录限制。

## Execution notes

- 在用户现有干净的 runtime-impl 分支原位实施，保留工作区可直接查看的改动，不自动提交本项目或推送远端。
- 基线 `mvn -q -pl backend/app -am test` 通过；新增工具注册断言先失败，再实现。
- PostgreSQL 容器测试验证 V11 迁移、JSONB 保存、跨应用重启恢复、会话隔离与删除会话级联清理。
- 第一轮全量 `*Test,*IT` 46 项通过。
- 独立只读审查提出四项问题：提交核对分页、Jackson 长原文恢复、HTTP 423 明确拒绝、基础文件转目录。回归测试均先复现失败，再修正。
- 提交历史遵循 Gitea Link 分页，核对期间固定分支 HEAD；通信结果不明时仍不重新发送 POST。
- 存储 JSON 解码允许恢复本服务已经接受并持久化的完整原文及累计修改，不额外加入更小的读取字符串限制。
- 本功能只使用现有分支上的 UTF-8 普通文件；Gitea 不支持的单批文件转目录和 .git 保留路径在编辑时明确拒绝。
- 最终 `mvn -q -pl backend/app -am test '-Dtest=*Test,*IT' '-Dsurefire.failIfNoSpecifiedTests=false'` 通过：51 项，0 失败、0 错误、0 跳过；`git diff --check` 通过。
- Gitea 请求通过本地 HTTP 服务模拟验证，未向用户真实仓库提交。PostgreSQL 测试使用真实容器。审查四项问题均已修正并由回归测试覆盖。

## 用户后续调整：展开修改集字段

- 用户要求移除 GitChangeSetEntity.stateData 的 JSON 存储。
- git_change_set 保存修改集元数据；git_file_change 按文件逐行保存路径、原始 blob SHA、原文和修改后内容，并用 file_sequence 保留编辑顺序。
- save 在一个事务内保存元数据并替换文件明细；find 使用一致的事务快照组装模型。
- V12 将旧 JSON 数据拆入两张表后删除 state_data；V11 保持不变，兼容已经应用过迁移的数据库。
- 已验证旧草稿迁移、null/空字符串、顺序、明细失败回滚、撤销后清理明细、跨应用重启及会话删除级联清理。
- 审查发现全量单条 INSERT 超出 PostgreSQL 绑定参数限制；11000 文件回归测试先复现 66000 参数错误，改为同一事务内每批 1000 条写入。
- 调整后全量后端测试（含 PostgreSQL 集成测试）51 项通过，修改集运行时读写不再使用 JSON。
