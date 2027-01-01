# Python 沙箱会话工作区与 MinIO 主备

## 目标与意图

让 Python 沙箱容器内的脚本能够像访问本地目录 / 云盘一样，直接读写 MinIO 上属于当前用户、当前会话的持久化目录：同一用户在同一对话中可以先生成 `report.csv`，下一轮调用 `run_python` 时直接读取或修改它。不同用户、不同会话之间严格隔离，每次执行仍创建独立的一次性 Python 容器，仅通过挂载共享该会话的文件。

### 目标

- 将私有桶 `data-agent-exports` 下的 `{userId}/{sessionId}/workspaces/` 映射为 Python 容器内的 `/workspace` 读写目录。
- 保持 Python 执行容器无网络（`network=none`）、无对象存储凭证、只读根文件系统与现有资源限制。
- 写入落盘可验证：脚本退出后必须确认写缓存全部回写到 MinIO 才返回成功并卸载，防止静默丢数据。
- 保留 `/work/output` 导出下载链路（`sandbox/{userId}/{runId}/`，7 天过期）与历史下载链接兼容。
- 会话删除时可靠清理对应 MinIO 工作区前缀；支持按主备手册进行人工切换与恢复。

### 非目标与反目标

- **非目标**：容器进程快照/恢复、脚本失败时的文件回滚、跨站点自动切换。
- **反目标**：容器内泄露 MinIO/STS 凭证或可访问外网/其他用户前缀；未确认回写完成就卸载或直接丢弃未上传缓存；同一会话并发写入导致数据互相覆盖。

## 方案对比与选型

考虑过三种实现路径：

1. **方案 A（已选定）：Docker 宿主机受信任挂载服务 + 按次 `rclone mount` + STS 临时凭证**
   - 在 Docker 宿主机部署独立挂载服务（双向 TLS），Java 后端每次执行向 MinIO STS 申请仅限 `{userId}/{sessionId}/workspaces/` 的临时凭证交给挂载服务；挂载服务按 `(userId, sessionId)` 互斥并启动 `rclone mount`（VFS writes 模式），验通后返回宿主机目录供 Docker API bind mount 到 `/workspace`；脚本退出后由挂载服务通过本地 `rclone rc` 确认 VFS 队列全部回写完成再卸载。
   - **取舍**：安全隔离与写回可靠性最好，但需要在 Docker 宿主机多部署一个常驻挂载服务（依赖 `rclone` + FUSE）。
2. **方案 B：使用 Docker Volume Plugin（如 `rclone` 卷插件）直接通过远程 Engine API 挂载**
   - 不维护宿主机挂载服务，Java 改动最小。
   - **舍弃原因**：卷创建参数可能把凭证留在 Docker 卷元数据/日志中；无法在卸载前可靠校验 VFS 写缓存是否排空；难以实现会话级互斥与异常恢复。
3. **方案 C：按方案 A 架构分两期交付（先挂载与回写，二期补 STS 与删除清理）**
   - 可更快完成首期联调，但首期不具备生产级凭证隔离。
   - **舍弃原因**：用户选择一步到位按方案 A 完整落地。

用户接受直接挂载 MinIO 的语义：脚本执行中途失败时，已经生效的文件修改或删除会保留；MinIO 主备异步复制下，主站突发故障可能导致最近写入丢失。

## 身份、路径与权限

- **身份来源**：`RunPythonTool` 从 `AccountToolContext` 取 `userId`，从 `AgentTool.SESSION_ID` 取 `sessionId`（由 `RunContext` 注入）。工具参数仍只接收 `code`，缺少身份或会话标识时拒绝执行。`SandboxExecutor` 和 `SandboxService` 接收 `(UUID userId, String sessionId, String code)`，内部生成独立的沙箱 `runId`。
- **路径映射**：私有桶 `data-agent-exports` 中使用 `{userId}/{sessionId}/workspaces/`（用户指定）。`sessionId` 遵循现有 `[a-zA-Z0-9_-]{1,100}` 约束。该前缀与现有的 `sandbox/{userId}/{runId}/` 互不冲突，不受 `sandbox-output-7d` 的 7 天过期规则影响。
- **STS 临时凭证**：基于 MinIO 内置 IAM 非 root 用户调用当前主站的 STS `AssumeRole`（内联会话 `Policy` 收窄权限）。每次执行签发独立临时凭证，有效期覆盖 1800 秒默认执行期限及清理余量（默认 3600 秒；若配置更长执行期限则同步延长）。
  - **账号分离**：后端下载/清理使用独立的后端服务 IAM 账号，STS 签发使用独立的非 root 签发 IAM 账号（开发环境由 `deploy/docker-sandbox/init_minio.py` 自动初始化对应非 root IAM 用户及策略，避免用 `minioadmin` root 账号调 STS）。
  - **工作区会话策略**：仅允许对 `data-agent-exports/{userId}/{sessionId}/workspaces/*` 执行 `s3:GetObject`、`s3:PutObject`、`s3:DeleteObject`、`s3:AbortMultipartUpload`、`s3:ListMultipartUploadParts`；`s3:ListBucket` 通过 `s3:prefix` 严格限制为 `{userId}/{sessionId}/workspaces` 与 `{userId}/{sessionId}/workspaces/*`；允许 `s3:GetBucketLocation`。禁止访问其他用户/会话、历史产物及对象版本管理操作。
  - **上传容器凭证**：单独签发仅限本次 `sandbox/{userId}/{runId}/*` 的上传凭证（含 `S3_SESSION_TOKEN`），`uploader.py` 支持传入 `aws_session_token`。

## 执行流程

1. **申请挂载**：Java 通过双向 TLS 请求 Docker 主机上的挂载服务，传递 `userId`、`sessionId`、`runId` 和工作区 STS 临时凭证。挂载服务按 `(userId, sessionId)` 互斥，同一会话已有活动执行或待恢复的未回写缓存时拒绝新任务。以 `runId` 标识挂载和缓存目录，重复请求按幂等处理。挂载服务只接受固定桶名和合法格式标识，由服务端自行拼装 `{userId}/{sessionId}/workspaces/` 前缀。
2. **启动并校验 `rclone mount`**：挂载服务在受保护的私有目录下为该 `runId` 创建独立缓存目录和挂载点，通过受保护的进程配置/临时受限文件传递凭证启动 `rclone mount`（启用 `--vfs-cache-mode writes`、独立 `--cache-dir`、本地回环 `--rc` 接口、UID/GID 映射为 `10001:10001`、禁用自动创建桶）。验证挂载点已真实挂载、目录可列举且 UID `10001` 可读写（空前缀场景同样可用）后返回宿主机挂载路径。挂载失败时立即清理并禁止启动脚本容器。
3. **运行 Python 容器**：`DockerPythonJobRunner` 通过现有远程 Docker Engine API 创建 `runner` 容器，新增宿主机挂载路径到容器 `/workspace` 的读写 bind mount。保留 `/work` 临时卷（存放只读脚本归档 `/work/script/main.py` 与导出目录 `/work/output`），容器 `WorkingDir` 改为 `/workspace`。`runner.py` 改为以绝对路径执行 `/work/script/main.py`。容器继续使用 UID `10001`、`network=none`、只读根文件系统和既有 CPU/内存/PID/`/tmp` 限制；凭证、缓存、管理接口和 Docker socket 全部留在容器外部。
4. **等待与回写校验**：等待脚本容器退出，超时或中断时强制停止容器。确认写入容器已完全停止后，Java 通知挂载服务执行排空与卸载：挂载服务通过本地 `rclone rc`（仅监听宿主机回环地址）检查该实例的 VFS 队列、正在上传的文件和错误状态，等待全部回写成功后再卸载并释放会话锁。执行成功要求脚本退出码为 0、回写校验成功且导出上传成功。脚本异常或超时后仍执行回写校验，保留已生效的修改与删除。
5. **导出下载产物**：脚本成功后按现有流程启动 `uploader` 容器从 `/work/output` 上传到 `sandbox/{userId}/{runId}/`（保留顶层普通文件、最多 10 个文件、单文件 ≤ 10 MiB、总计 ≤ 20 MiB 限制），传入本次限权上传 STS 凭证。历史下载链接仍按登录用户和 `runId` 读取独立副本。更新 `RunPythonTool` 描述，说明 `/workspace` 在同会话内持久化、失败保留已生效改动以及 `/work/output` 导出规则。
6. **清理与故障恢复**：清理本次 `runner`/`uploader` 容器和 `/work` 临时卷；失败时仅清理本次 `sandbox/{userId}/{runId}/` 导出对象，不删除工作区。若回写超时、`rclone` 进程失联或状态不明，挂载服务返回明确错误，将该执行标记为 `RECOVERY_REQUIRED`，保留该 `runId` 的缓存目录与持久化状态记录并阻止同会话再次写入。挂载服务以专用非 root 宿主机用户运行（仅需 FUSE `user_allow_other` 权限，不挂载 `/var/run/docker.sock`）；服务重启后，所有未完成卸载的遗留记录自动转为 `RECOVERY_REQUIRED` 并维持会话锁，由运维或后端先确认旧容器已停止，再通过挂载服务附带的本地运维 CLI（`inspect` / `flush` / `unlock`，仅限宿主机本机调用）核对主站对象与本地缓存、重新授权排空或人工确认后解锁，禁止跨站自动重放。

## 生命周期与主备

- **会话工作区清理（无新表同步清理）**：`{userId}/{sessionId}/workspaces/` 随会话保留，不受 `sandbox/` 七天生命周期影响，不新增数据库清理任务表。用户删除空闲会话（`DELETE /conversations/{sessionId}`）时按以下顺序同步执行：
  1. 先向挂载服务确认 `(userId, sessionId)` 无活动挂载且无 `RECOVERY_REQUIRED` 锁；若存在活动挂载或恢复锁，直接拒绝删除（返回冲突错误），绝不静默丢弃未回写缓存。
  2. 再同步分页删除 MinIO 中 `{userId}/{sessionId}/workspaces/` 前缀下的所有对象、历史版本与删除标记；若 MinIO 不可用或删除失败，直接返回错误并保留 Postgres 中的会话记录，待故障恢复后由用户重试，避免产生孤儿文件。
  3. MinIO 清理成功后，再删除 Postgres 中的会话记录。
  工作区容量与宿主机缓存容量单独监控，由部署方按需设置配额。
- **主备部署与人工切换**：按 [主备手册](../../../deploy/docker-sandbox/minio-failover.md) 部署两个独立站点。Java、上传容器和挂载服务统一指向当前主站的 HTTPS 业务入口。切换时暂停任务、隔离旧主写入、核对复制进度与最近文件；人工切到备站后重新签发凭证并建立新挂载。旧主恢复后先核对版本与复制积压，再决定是否切回。

## 留给实现阶段与已拍板的工程选择

- **已拍板（由设计阶段确定，可在审阅时调整）**：
  - 宿主机挂载服务放在 `sandbox/mount-service/`，使用 Python 3.12 标准库（HTTPS + 双向 TLS、JSON API、本地状态持久化）实现，并附带宿主机本地运维 CLI（`inspect` / `flush` / `unlock`），尽量减少宿主机额外依赖。
  - 挂载服务不直接访问 `/var/run/docker.sock`，重启后将未完成卸载的记录统一标为 `RECOVERY_REQUIRED` 并维持会话锁，避免赋予挂载服务宿主机 root 等效权限。
  - 后端 STS 调用使用 AWS SDK v2 `sts` 模块，基于 MinIO 内置 IAM 非 root 用户调用 `AssumeRole`，并将后端下载/清理账号与 STS 签发账号分离。
  - 会话删除采用无新表同步清理：先确认挂载服务无锁并同步清空 MinIO 前缀与历史版本，成功后才删除 Postgres 会话记录；有锁或清理失败时直接报错保留会话，不静默丢弃缓存、不产生孤儿文件。
- **留给实现者**：挂载服务内部接口字段命名、监控指标暴露方式、以及在真实 Docker + MinIO 环境下验证具体 `rclone` 版本的权限、空前缀和 VFS 回写检查参数后再完成全链路联调。

## 验收标准

- **同会话持久化与失败语义**：同会话连续执行两次 `run_python`，第二次立即读取第一次在 `/workspace` 写入的文件；覆盖或删除后抛异常，下一次能观察到已生效改动；`/work/output` 历史下载链接内容保持不变。
- **隔离与零凭证**：不同用户同名会话、同一用户不同会话彼此隔离；使用签发的受限 STS 凭证尝试跨前缀列举、读取、覆盖、删除均被 MinIO 拒绝；检查 Python 容器内无凭证环境变量、无网络、无 Docker socket。
- **异常与回写保障**：覆盖空目录挂载、同会话并发拒绝、超时强杀、上传失败、挂载服务重启核对和凭证过期场景；模拟慢速/失败回写，确认未完成回写时绝不返回成功或丢弃缓存。
- **删除清理与主备演练**：验证会话删除时同步分页清理 MinIO 对象及历史版本；验证存在活动挂载或 `RECOVERY_REQUIRED` 锁时删除被拒绝且不丢弃缓存；验证 MinIO 失败时保留会话记录、重试后可彻底删净；演练主站断开、人工切备站、备站读写与旧主恢复，记录实际复制缺口。
