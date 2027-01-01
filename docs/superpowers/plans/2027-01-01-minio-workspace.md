# Python 沙箱 MinIO 会话工作区 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** 将 MinIO 私有桶 `data-agent-exports` 下的 `{userId}/{sessionId}/workspaces/` 通过 Docker 宿主机受信任挂载服务（`rclone mount` + STS 临时凭证 + VFS 回写校验）直接挂载为 Python 沙箱容器内的 `/workspace` 读写目录，并在删除空闲会话时同步清理该工作区。

**Architecture:** Java 后端在每次 `run_python` 调用时通过 AWS SDK v2 `StsClient` 向 MinIO 申请仅限 `{userId}/{sessionId}/workspaces/` 的工作区临时凭证和仅限 `sandbox/{userId}/{runId}/` 的上传临时凭证；通过双向 TLS 调用 Docker 宿主机上的 Python 3.12 挂载服务（`sandbox/mount-service/`）按 `(userId, sessionId)` 互斥启动 `rclone mount`，再经远程 Docker Engine API 将宿主机挂载路径 bind mount 到无网络、无凭证的 Python 容器 `/workspace`；脚本退出后强制停止写入容器并由挂载服务通过本地 `rclone rc` 确认 VFS 写缓存全部回写成功再卸载。删除空闲会话时同步确认无挂载锁并分页清空该前缀的所有对象及历史版本，成功后才删除 Postgres 会话记录。

**Tech Stack:** Java 17+, Spring Boot, AWS SDK v2 (`s3`, `sts` `2.31.10`), Docker Engine API v1.45 (mTLS), Python 3.12 stdlib (`http.server`, `ssl`, `subprocess`, `unittest`), `boto3==1.37.18`, `rclone` + FUSE (`user_allow_other`), MinIO IAM/STS.

**Spec:** [2027-01-01-minio-workspace-design.md](file:///e:/IdeaProjects/agent-root/agent/docs/superpowers/specs/2027-01-01-minio-workspace-design.md)

## Global Constraints

- 遵守仓库 `AGENTS.md`：禁止使用 `var` 声明 Java 变量；禁止防御性编程；禁止内部类（目标类的静态 `Builder` 除外），生产与测试代码均不得使用成员内部类、局部类、匿名类或嵌套 `record`/`enum`/`interface`；除数据库 Entity 外，纯数据、无业务逻辑的类统一放在 `backend/model` 的 `com.dataagent.model.sandbox`。
- MinIO 工作区路径固定为 `data-agent-exports/{userId}/{sessionId}/workspaces/`；`sessionId` 必须匹配 `[a-zA-Z0-9_-]{1,100}`；现有导出产物路径保持 `sandbox/{userId}/{runId}/`（7 天过期）。
- Python 执行容器保持 UID `10001:10001`、`network=none`、只读根文件系统、无任何对象存储凭证、无 Docker socket。
- 挂载服务不直接访问 `/var/run/docker.sock`，重启后所有未完成卸载的本地记录统一标为 `RECOVERY_REQUIRED` 并维持会话锁。
- 不新增数据库表，会话删除采用“先查锁、再同步清空 MinIO 前缀与历史版本、最后删 Postgres 会话”的同步清理。
- STS 临时凭证默认有效期 `3600` 秒，当 `activeDeadlineSeconds` 更长时至少覆盖 `activeDeadlineSeconds + 1800` 秒。

## Review Focus

- **挂载回写成功但脚本失败**：脚本修改/删除 `/workspace` 后以非 0 退出码退出时，必须仍然执行 VFS 回写校验与卸载（保留已生效改动），但向调用方抛出脚本失败异常且不上传 `/work/output`。
- **回写失败或超时导致 `RECOVERY_REQUIRED`**：`rclone rc` 报告上传错误、超时或进程失联时，绝不返回成功、绝不删除本地缓存目录，必须保持会话锁并拒绝同会话的后续挂载和会话删除。
- **空前缀首次挂载**：全新会话在 MinIO 中尚无 `{userId}/{sessionId}/workspaces/` 任何对象时，`rclone mount` 仍须成功挂载、可列举、UID `10001` 可创建新文件。
- **非合法 `sessionId` 或跨前缀注入**：`sessionId` 含 `..`、`/`、空白或超长，以及重复 `runId` 幂等请求在 Java 侧和挂载服务侧均须明确拒绝或幂等返回，不得拼出越权前缀。
- **版本化桶的会话删除**：启用 MinIO 站点复制（版本控制开启）后，删除工作区不能只调用 `listObjectsV2`，必须分页调用 `listObjectVersions` 删除所有历史版本和删除标记（DeleteMarker），且在删除失败时保留 Postgres 会话记录。

---

### Task 1: 更新 Python 沙箱执行脚本与上传脚本

**Files:**
- Modify: `sandbox/python-runner/runner.py`
- Modify: `sandbox/python-runner/uploader.py`
- Modify: `sandbox/python-runner/tests/test_runner.py`
- Modify: `sandbox/python-runner/tests/test_uploader.py`

**Interfaces:**
- Consumes: 环境变量 `S3_ENDPOINT`, `S3_REGION`, `S3_BUCKET`, `S3_PATH_STYLE`, `S3_OUTPUT_PREFIX`, `S3_ACCESS_KEY`, `S3_SECRET_KEY`, 可选 `S3_SESSION_TOKEN`；容器内绝对路径 `/work/script/main.py` 与 `/work/output`。
- Produces: 容器在任意 `WorkingDir`（如 `/workspace`）下均可由 `runner.py` 执行 `/work/script/main.py`，并由 `uploader.py` 使用 STS `S3_SESSION_TOKEN` 上传 `/work/output` 顶层普通文件。

- [ ] **Step 1: 为 `runner.py` 与 `uploader.py` 编写失败测试**

在 `sandbox/python-runner/tests/test_runner.py` 新增测试 `test_runs_absolute_script_path_from_workspace_cwd`：断言 `runner.main()` 调用 `subprocess.Popen` 时传入 `[sys.executable, "-I", "/work/script/main.py"]`，且在当前工作目录非 `/work` 时仍能执行。
在 `sandbox/python-runner/tests/test_uploader.py` 新增测试 `test_storage_passes_session_token_and_uploads_work_output`：设置 `S3_SESSION_TOKEN="tok-123"` 并 mock `boto3.client` 与 `upload`，断言 `boto3.client` 收到 `aws_session_token="tok-123"`，且 `main()` 传入 `Path("/work/output")`；同时断言未设置 `S3_SESSION_TOKEN` 时不报错且不传无效 token。

- [ ] **Step 2: 运行测试确认失败**

Run: `python -m unittest discover -s sandbox/python-runner/tests -v`
Expected: FAIL（`runner.py` 仍使用相对路径 `"script/main.py"`，`uploader.py` 未传 `aws_session_token` 且仍使用 `Path("output")`）。

- [ ] **Step 3: 更新 `runner.py` 与 `uploader.py`**

在 `sandbox/python-runner/runner.py` 中将 `subprocess.Popen` 参数改为 `[sys.executable, "-I", "/work/script/main.py"]`。
在 `sandbox/python-runner/uploader.py` 中：
- `storage()` 读取 `os.environ.get("S3_SESSION_TOKEN")`，非空时作为 `aws_session_token` 传给 `boto3.client(...)`。
- `main()` 将上传目录改为 `Path("/work/output")`。

- [ ] **Step 4: 运行单元测试确认通过**

Run: `python -m unittest discover -s sandbox/python-runner/tests -v`
Expected: PASS（全部用例通过）。

- [ ] **Step 5: 提交改动**

```bash
git add sandbox/python-runner/runner.py sandbox/python-runner/uploader.py sandbox/python-runner/tests/
git commit -m "feat(sandbox): use absolute paths in runner/uploader and support S3 session token"
```

---

### Task 2: 新增沙箱工作区模型与配置属性（`backend/model`）

**Files:**
- Create: `backend/model/src/main/java/com/dataagent/model/sandbox/SandboxStsCredentials.java`
- Create: `backend/model/src/main/java/com/dataagent/model/sandbox/SandboxMountProperties.java`
- Create: `backend/model/src/main/java/com/dataagent/model/sandbox/WorkspaceMountLease.java`
- Create: `backend/model/src/main/java/com/dataagent/model/sandbox/WorkspaceSessionLockState.java`
- Create: `backend/model/src/main/java/com/dataagent/model/sandbox/SandboxRunRequest.java`
- Modify: `backend/model/src/main/java/com/dataagent/model/sandbox/SandboxStorageProperties.java`
- Modify: `backend/app/src/main/resources/application.properties`
- Modify: `backend/sandbox/src/main/java/com/dataagent/sandbox/SandboxConfiguration.java`
- Modify: `backend/sandbox/src/test/java/com/dataagent/sandbox/SandboxConfigurationTest.java`

**Interfaces:**
- Consumes: `SandboxStorageProperties`、`SandboxDockerProperties`。
- Produces:
  - `public record SandboxStsCredentials(String accessKeyId, String secretAccessKey, String sessionToken, Instant expiration)`
  - `public record WorkspaceMountLease(UUID runId, String hostPath)`
  - `public enum WorkspaceSessionLockState { FREE, ACTIVE, RECOVERY_REQUIRED }`
  - `public record SandboxRunRequest(UUID runId, String code, String outputPrefix, String workspaceHostPath, SandboxStsCredentials uploadCredentials)`
  - `SandboxMountProperties`（`@ConfigurationProperties(prefix = "app.sandbox.mount")`：`endpoint` 默认 `https://docker-host:8443`、`keyStore`、`keyStorePassword`、`trustStore`、`trustStorePassword`、`requestTimeoutSeconds = 10`、`flushTimeoutSeconds = 120`）
  - `SandboxStorageProperties` 新增：`stsEndpoint`（可为空，默认回退 `endpoint`）、`stsAccessKey`、`stsSecretKey`、`stsRoleArn`（默认 `arn:aws:iam:::role/data-agent-sandbox`）、`stsDurationSeconds = 3600L`、`workspacePrefix(UUID userId, String sessionId)` 静态或独立工具方法不放入 model（保持 model 纯数据）。

- [ ] **Step 1: 在 `SandboxConfigurationTest.java` 编写配置绑定失败测试**

新增测试 `bindsMountAndStsProperties`：加载 `SandboxConfiguration`，注入 `app.sandbox.enabled=true`、`app.sandbox.mount.endpoint=https://mount.internal:8443`、`app.sandbox.mount.flush-timeout-seconds=90`、`app.sandbox.storage.sts-access-key=sts-user`、`app.sandbox.storage.sts-duration-seconds=4200`，断言 `SandboxMountProperties` 与 `SandboxStorageProperties` 绑定值准确。

- [ ] **Step 2: 运行测试确认失败**

Run: `mvn -pl backend/sandbox -am "-Dtest=SandboxConfigurationTest" test`
Expected: FAIL（编译失败，缺少 `SandboxMountProperties` 及 STS 字段）。

- [ ] **Step 3: 创建 5 个顶层模型类并更新属性类与 `application.properties`**

按 `AGENTS.md` 规范在 `backend/model/src/main/java/com/dataagent/model/sandbox/` 下各自创建独立顶层文件（不使用 `var`，不使用内部类）；更新 `SandboxStorageProperties`、`SandboxConfiguration`（`@EnableConfigurationProperties` 加入 `SandboxMountProperties.class`）和 `application.properties`（添加 `app.sandbox.mount.*` 和 `app.sandbox.storage.sts-*` 配置项）。

- [ ] **Step 4: 运行测试确认通过**

Run: `mvn -pl backend/sandbox -am "-Dtest=SandboxConfigurationTest" test`
Expected: PASS。

- [ ] **Step 5: 提交改动**

```bash
git add backend/model/src/main/java/com/dataagent/model/sandbox/ backend/sandbox/src/main/java/com/dataagent/sandbox/SandboxConfiguration.java backend/sandbox/src/test/java/com/dataagent/sandbox/SandboxConfigurationTest.java backend/app/src/main/resources/application.properties
git commit -m "feat(sandbox): add mount properties, STS credentials, and workspace models"
```

---

### Task 3: 实现 MinIO STS 临时凭证签发器（`backend/app`）

**Files:**
- Modify: `backend/app/pom.xml`
- Modify: `backend/app/src/main/java/com/dataagent/app/config/PythonSandboxConfiguration.java`
- Create: `backend/app/src/main/java/com/dataagent/app/sandbox/SandboxCredentialIssuer.java`
- Create: `backend/app/src/test/java/com/dataagent/app/sandbox/SandboxCredentialIssuerTest.java`
- Create: `backend/app/src/test/java/com/dataagent/app/sandbox/SandboxStsStub.java`
- Modify: `backend/app/src/test/java/com/dataagent/app/sandbox/PythonSandboxConfigurationTest.java`

**Interfaces:**
- Consumes: `SandboxStorageProperties`, `SandboxDockerProperties`, `SandboxStsCredentials`, AWS SDK v2 `StsClient`.
- Produces:
  - `PythonSandboxConfiguration.sandboxStsClient(SandboxStorageProperties storage)` Bean
  - `SandboxCredentialIssuer.issueWorkspaceCredentials(UUID userId, String sessionId) -> SandboxStsCredentials`
  - `SandboxCredentialIssuer.issueUploadCredentials(UUID userId, UUID runId) -> SandboxStsCredentials`
  - `SandboxCredentialIssuer.workspacePrefix(UUID userId, String sessionId) -> String`（返回 `userId + "/" + sessionId + "/workspaces/"`）

- [ ] **Step 1: 编写 `SandboxCredentialIssuerTest` 与 `SandboxStsStub` 失败测试**

在 `SandboxStsStub` 中通过 `Proxy.newProxyInstance` 捕获 `AssumeRoleRequest` 并返回固定 `AssumeRoleResponse`（避免匿名内部类，使用独立顶层类 `SandboxStsStub` 实现 `InvocationHandler`）。
在 `SandboxCredentialIssuerTest` 中编写以下测试：
- `issuesWorkspaceCredentialsScopedToUserSessionWorkspacesPrefix`：断言 `AssumeRoleRequest.policy()` JSON 中：
  - 对象级 `Resource` 精确为 `arn:aws:s3:::data-agent-exports/{userId}/{sessionId}/workspaces/*`；
  - `Action` 仅包含 `s3:GetObject`, `s3:PutObject`, `s3:DeleteObject`, `s3:AbortMultipartUpload`, `s3:ListMultipartUploadParts`（不含版本管理或 `*`）；
  - `s3:ListBucket` 的 `Condition` 将 `s3:prefix` 严格限定为 `{userId}/{sessionId}/workspaces` 与 `{userId}/{sessionId}/workspaces/*`；
  - 允许 `s3:GetBucketLocation`；
  - `durationSeconds` 为 `3600`（当 `activeDeadlineSeconds=1800`）。
- `extendsDurationWhenActiveDeadlineIsLonger`：当 `activeDeadlineSeconds=3600`、`stsDurationSeconds=3600` 时，断言 `durationSeconds >= 5400`。
- `issuesUploadCredentialsScopedToRunOutputPrefix`：断言 `AssumeRoleRequest.policy()` 仅允许对 `arn:aws:s3:::data-agent-exports/sandbox/{userId}/{runId}/*` 执行上传相关操作。
- `rejectsInvalidSessionId`（Review Focus）：传入 `../other`、`a/b`、空串时抛出 `IllegalArgumentException`。
在 `PythonSandboxConfigurationTest` 中断言 `StsClient.class` 和 `SandboxCredentialIssuer.class` 在 `app.sandbox.enabled=true` 时完成装配。

- [ ] **Step 2: 运行测试确认失败**

Run: `mvn -pl backend/app -am "-Dtest=SandboxCredentialIssuerTest,PythonSandboxConfigurationTest" test`
Expected: FAIL（缺少 `sts` 依赖与 `SandboxCredentialIssuer`）。

- [ ] **Step 3: 引入 AWS SDK `sts` 依赖并实现 `SandboxCredentialIssuer`**

在 `backend/app/pom.xml` 添加 `software.amazon.awssdk:sts:2.31.10`。
在 `PythonSandboxConfiguration` 新增 `StsClient sandboxStsClient(SandboxStorageProperties storage)` Bean（使用 `stsEndpoint` 或回退 `endpoint`，使用 `stsAccessKey` / `stsSecretKey`）。
实现 `SandboxCredentialIssuer`：校验 `sessionId` 匹配 `[a-zA-Z0-9_-]{1,100}`，生成最小权限 JSON 策略并调用 `StsClient.assumeRole`，返回 `SandboxStsCredentials`。

- [ ] **Step 4: 运行测试确认通过**

Run: `mvn -pl backend/app -am "-Dtest=SandboxCredentialIssuerTest,PythonSandboxConfigurationTest" test`
Expected: PASS。

- [ ] **Step 5: 提交改动**

```bash
git add backend/app/pom.xml backend/app/src/main/java/com/dataagent/app/config/PythonSandboxConfiguration.java backend/app/src/main/java/com/dataagent/app/sandbox/SandboxCredentialIssuer.java backend/app/src/test/java/com/dataagent/app/sandbox/
git commit -m "feat(sandbox): add MinIO STS credential issuer with prefix-scoped session policies"
```

---

### Task 4: 实现 Docker 宿主机受信任挂载服务与运维 CLI（`sandbox/mount-service/`）

**Files:**
- Create: `sandbox/mount-service/state.py`
- Create: `sandbox/mount-service/rclone_manager.py`
- Create: `sandbox/mount-service/server.py`
- Create: `sandbox/mount-service/cli.py`
- Create: `sandbox/mount-service/tests/test_state.py`
- Create: `sandbox/mount-service/tests/test_rclone_manager.py`
- Create: `sandbox/mount-service/tests/test_server.py`
- Create: `sandbox/mount-service/tests/test_cli.py`

**Interfaces:**
- Consumes: 宿主机已安装的 `rclone` 与 `fusermount3`/`umount`；环境变量或配置文件提供的 `MOUNT_BASE_DIR`, `STATE_DIR`, `S3_ENDPOINT`, `S3_REGION`, `S3_BUCKET`, `S3_PATH_STYLE`, `TLS_CERT`, `TLS_KEY`, `TLS_CLIENT_CA`, `BIND_HOST`, `BIND_PORT`。
- Produces:
  - HTTPS mTLS API：
    - `POST /v1/mounts`：请求体 `{"userId", "sessionId", "runId", "credentials": {"accessKeyId", "secretAccessKey", "sessionToken"}}`；成功返回 `200 {"runId", "hostPath"}`；同 `(userId, sessionId)` 已有 `ACTIVE` 或 `RECOVERY_REQUIRED` 锁且 `runId` 不同时返回 `409`；相同 `runId` 已处于 `MOUNTED` 时幂等返回 `200`；非法 `userId`/`sessionId` 返回 `400`。
    - `POST /v1/mounts/{runId}/unmount`：等待 VFS 队列与正在上传文件清零且无传输错误后卸载并释放锁，返回 `200 {"status": "UNMOUNTED"}`；回写超时/报错/进程失联时将记录转为 `RECOVERY_REQUIRED`、保留缓存目录与会话锁，返回 `500` 或 `504`。
    - `GET /v1/sessions/{userId}/{sessionId}/status`：返回 `200 {"state": "FREE"|"ACTIVE"|"RECOVERY_REQUIRED", "runId": "...|null"}`。
  - 本地运维 CLI：`python3 cli.py inspect`、`python3 cli.py flush --run-id <id> --credentials-file <path>`、`python3 cli.py unlock --run-id <id>`。

- [ ] **Step 1: 为状态机与启动恢复编写失败测试（`test_state.py`）**

编写测试覆盖：
- `test_acquire_and_release_session_lock`：正常加锁、查状态 `ACTIVE`、释放后 `FREE`。
- `test_rejects_concurrent_run_for_same_session`：同 `(userId, sessionId)` 不同 `runId` 抛出冲突错误；不同用户同名 `sessionId` 允许并发。
- `test_idempotent_mount_for_same_run_id`：相同 `runId` 返回已有记录。
- `test_startup_marks_leftover_records_recovery_required`：模拟进程重启重新加载状态目录，原有 `MOUNTING`/`MOUNTED`/`FLUSHING` 记录全部转为 `RECOVERY_REQUIRED`，且保持会话锁和缓存目录路径。

- [ ] **Step 2: 为 `rclone_manager.py` 编写失败测试（`test_rclone_manager.py`）**

通过注入/mock 子进程与回环 `rclone rc` 调用，编写测试覆盖：
- `test_mount_uses_scoped_prefix_vfs_writes_and_uid_10001`：验证生成的 `rclone` 命令行包含 `--vfs-cache-mode writes`、独立 `--cache-dir`、`--uid 10001`、`--gid 10001`、`--allow-other`、`--s3-no-check-bucket`、远程路径 `remote:{bucket}/{userId}/{sessionId}/workspaces`，以及权限为 `0600` 的临时配置文件包含 `session_token`。
- `test_mount_verifies_empty_prefix_and_uid_10001_writable`（Review Focus）：验证空前缀挂载后执行列举和可写探测；探测失败时终止 `rclone` 并清理挂载点。
- `test_unmount_waits_for_delayed_vfs_writeback`（Review Focus）：mock `rclone rc vfs/stats` 首次返回 `uploadsInProgress=1, uploadsQueued=1`，第二次返回 `0, 0, errors=0`，确认不会提前卸载，待清零后才执行 `umount` 并删除临时凭证文件与缓存。
- `test_unmount_preserves_cache_on_vfs_error_or_timeout`（Review Focus）：mock `rclone rc` 返回非零错误或超时或进程提前退出，断言抛出异常且**保留** `cache_dir`。

- [ ] **Step 3: 为 `server.py` 与 `cli.py` 编写失败测试（`test_server.py`, `test_cli.py`）**

编写测试覆盖：
- `POST /v1/mounts` 正常返回、非法 `sessionId`（如 `../x`）返回 `400`、会话锁定返回 `409`、相同 `runId` 幂等返回 `200`。
- `POST /v1/mounts/{runId}/unmount` 成功释放锁；回写失败时返回 `500` 且 `GET /v1/sessions/{userId}/{sessionId}/status` 返回 `RECOVERY_REQUIRED`。
- `cli.py inspect` 列出锁定记录；`cli.py flush` 传入新凭证触发排空并释放锁；`cli.py unlock` 清理本地记录并释放锁。

- [ ] **Step 4: 运行测试确认失败**

Run: `python -m unittest discover -s sandbox/mount-service/tests -v`
Expected: FAIL（模块尚未创建）。

- [ ] **Step 5: 实现 `state.py`, `rclone_manager.py`, `server.py`, `cli.py`**

使用 Python 3.12 标准库实现：
- `state.py`：基于 `STATE_DIR` 的原子写 JSON 持久化与文件锁/线程锁；重启加载时将所有未卸载记录标为 `RECOVERY_REQUIRED`。
- `rclone_manager.py`：受控生成 `0600` 临时 `rclone.conf`，启动 `rclone mount`（本地回环 `--rc-addr 127.0.0.1:<ephemeral>`），校验挂载点与空前缀可读写；卸载前轮询 `vfs/stats` 与 `core/stats` 直至队列和进行中上传为 0 且无错误；异常时保留缓存目录。
- `server.py`：基于 `ThreadingHTTPServer` + `ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)`（强制 `ssl.CERT_REQUIRED` 校验客户端证书）提供上述 3 个 JSON 接口。
- `cli.py`：`argparse` 实现 `inspect` / `flush` / `unlock`。

- [ ] **Step 6: 运行全部挂载服务单元测试确认通过**

Run: `python -m unittest discover -s sandbox/mount-service/tests -v`
Expected: PASS。

- [ ] **Step 7: 提交改动**

```bash
git add sandbox/mount-service/
git commit -m "feat(sandbox): add host mTLS rclone mount service and recovery CLI"
```

---

### Task 5: 实现 Java 挂载服务客户端并改造 `DockerPythonJobRunner`（`backend/sandbox`）

**Files:**
- Create: `backend/sandbox/src/main/java/com/dataagent/sandbox/WorkspaceMountClient.java`
- Create: `backend/sandbox/src/main/java/com/dataagent/sandbox/WorkspaceMountConflictException.java`
- Modify: `backend/sandbox/src/main/java/com/dataagent/sandbox/SandboxConfiguration.java`
- Modify: `backend/sandbox/src/main/java/com/dataagent/sandbox/PythonJobRunner.java`
- Modify: `backend/sandbox/src/main/java/com/dataagent/sandbox/DockerPythonJobRunner.java`
- Create: `backend/sandbox/src/test/java/com/dataagent/sandbox/WorkspaceMountClientTest.java`
- Modify: `backend/sandbox/src/test/java/com/dataagent/sandbox/DockerPythonJobRunnerTest.java`

**Interfaces:**
- Consumes: `SandboxMountProperties`, `SandboxStsCredentials`, `WorkspaceMountLease`, `WorkspaceSessionLockState`, `SandboxRunRequest`.
- Produces:
  - `WorkspaceMountClient`:
    - `WorkspaceMountLease mount(UUID userId, String sessionId, UUID runId, SandboxStsCredentials credentials, long deadline) throws InterruptedException`
    - `void unmount(UUID runId, long deadline) throws InterruptedException`
    - `WorkspaceSessionLockState sessionStatus(UUID userId, String sessionId)`
  - `PythonJobRunner.run(SandboxRunRequest request) -> PythonOutput`
  - `SandboxConfiguration.sandboxWorkspaceMountClient(SandboxMountProperties properties)` Bean

- [ ] **Step 1: 编写 `WorkspaceMountClientTest` 与更新 `DockerPythonJobRunnerTest` 失败测试**

在 `WorkspaceMountClientTest`（复用现有 `SandboxTestHttpsConfigurator` 搭建本地 mTLS 测试服务器）中测试：
- `mountsAndReturnsLease`：断言 `POST /v1/mounts` 携带 `userId`, `sessionId`, `runId`, `credentials` 并解析 `WorkspaceMountLease`。
- `throwsConflictExceptionWhenSessionLocked`：服务端返回 `409` 时抛出 `WorkspaceMountConflictException`。
- `unmountsWithFlushTimeout`：断言 `POST /v1/mounts/{runId}/unmount` 正常返回，服务端返回 `500`/`504` 时抛出 `IllegalStateException`。
- `queriesSessionStatus`：解析 `FREE`/`ACTIVE`/`RECOVERY_REQUIRED`。

在 `DockerPythonJobRunnerTest` 中更新并新增测试：
- 断言 `runner` 容器 `HostConfig.Mounts` 同时包含 `/work` 命名卷和 `workspaceHostPath -> /workspace` 读写 bind mount（`Type=bind`, `ReadOnly=false`），且 `WorkingDir` 为 `"/workspace"`，`NetworkMode` 为 `"none"`，无 `S3_*` 环境变量。
- 断言 `uploader` 容器 `Env` 包含 `S3_ACCESS_KEY`, `S3_SECRET_KEY`, `S3_SESSION_TOKEN`（来自 `SandboxRunRequest.uploadCredentials()`），且不挂载 `/workspace`。
- 断言脚本非 0 退出或超时时，在 `run()` 抛出异常前已强制删除/停止 `runner` 容器（确保不会在写入进程存活时触发外部卸载）。

- [ ] **Step 2: 运行测试确认失败**

Run: `mvn -pl backend/sandbox -am "-Dtest=WorkspaceMountClientTest,DockerPythonJobRunnerTest" test`
Expected: FAIL。

- [ ] **Step 3: 实现 `WorkspaceMountClient` 并更新 `SandboxConfiguration`、`PythonJobRunner`、`DockerPythonJobRunner`**

- 在 `SandboxConfiguration` 中提取共享的 PKCS12 `SSLContext` 构建私有方法，为 `DockerEngineClient` 和 `WorkspaceMountClient` 各自装配 mTLS `HttpClient`（均强制 `https`）。
- 在 `WorkspaceMountClient` 中实现 `mount`、`unmount`、`sessionStatus`（不记录凭证到日志）。
- 更新 `PythonJobRunner.run(SandboxRunRequest request)` 及 `DockerPythonJobRunner`：新增 `/workspace` bind mount、将 `runner` 的 `WorkingDir` 改为 `/workspace`、`uploader` 改用 `request.uploadCredentials()` 注入 `S3_ACCESS_KEY`/`S3_SECRET_KEY`/`S3_SESSION_TOKEN`。

- [ ] **Step 4: 运行测试确认通过**

Run: `mvn -pl backend/sandbox -am "-Dtest=WorkspaceMountClientTest,DockerPythonJobRunnerTest,SandboxConfigurationTest" test`
Expected: PASS。

- [ ] **Step 5: 提交改动**

```bash
git add backend/sandbox/
git commit -m "feat(sandbox): add mTLS WorkspaceMountClient and bind-mount /workspace in DockerPythonJobRunner"
```

---

### Task 6: 接入 `RunPythonTool`、`SandboxService` 与无新表同步会话清理（`backend/tool`, `backend/app`）

**Files:**
- Modify: `backend/tool/src/main/java/com/dataagent/tool/sandbox/SandboxExecutor.java`
- Modify: `backend/tool/src/main/java/com/dataagent/tool/sandbox/RunPythonTool.java`
- Modify: `backend/app/src/main/java/com/dataagent/app/sandbox/SandboxService.java`
- Modify: `backend/app/src/main/java/com/dataagent/app/sandbox/SandboxFileStore.java`
- Create: `backend/app/src/main/java/com/dataagent/app/sandbox/SandboxWorkspaceCleaner.java`
- Modify: `backend/app/src/main/java/com/dataagent/app/conversation/ConversationSessionService.java`
- Modify: `backend/tool/src/test/java/com/dataagent/tool/sandbox/RunPythonToolTest.java`
- Modify: `backend/app/src/test/java/com/dataagent/app/sandbox/SandboxServiceTest.java`
- Modify: `backend/app/src/test/java/com/dataagent/app/sandbox/SandboxFileStoreTest.java`
- Modify: `backend/app/src/test/java/com/dataagent/app/sandbox/SandboxS3Stub.java`
- Create: `backend/app/src/test/java/com/dataagent/app/sandbox/SandboxWorkspaceCleanerTest.java`
- Modify: `backend/app/src/test/java/com/dataagent/app/conversation/ConversationSessionServiceTest.java`

**Interfaces:**
- Consumes: `SandboxCredentialIssuer`, `WorkspaceMountClient`, `PythonJobRunner`, `SandboxFileStore`, `AccountToolContext`, `AgentTool.SESSION_ID`.
- Produces:
  - `SandboxExecutor.execute(UUID userId, String sessionId, String code) -> SandboxResult`
  - `SandboxFileStore.deleteWorkspace(UUID userId, String sessionId) -> void`（分页调用 `listObjectVersions` 删除全部版本与 `DeleteMarker`）
  - `SandboxWorkspaceCleaner.cleanBeforeSessionDelete(UUID userId, String sessionId) -> void`

- [ ] **Step 1: 编写失败单元测试**

- `RunPythonToolTest`：
  - 验证同时提取 `AccountToolContext.userId()` 与 `AgentTool.SESSION_ID` 传入 `SandboxExecutor.execute(userId, sessionId, code)`。
  - 验证缺少 `SESSION_ID` 或 `SESSION_ID` 不匹配 `[a-zA-Z0-9_-]{1,100}` 时拒绝执行。
  - 验证工具描述包含 `/workspace` 会话持久化说明、失败保留已生效改动说明及 `/work/output` 导出规则。
- `SandboxServiceTest`：
  - 正常执行顺序：签发工作区与上传 STS 凭证 → `mount` → `runner.run` → `unmount`（校验回写）→ `files.list` 返回结果。
  - 脚本失败时（Review Focus）：`runner.run` 抛异常后仍调用 `unmount` 完成回写，仅清理 `sandbox/{userId}/{runId}/` 导出文件，不删除工作区，并向上抛出原异常。
  - `unmount` 回写失败时（Review Focus）：即使脚本返回退出码 0，整体仍抛出异常，绝不返回成功。
  - 挂载失败时不启动 `runner`。
- `SandboxFileStoreTest`（更新 `SandboxS3Stub` 支持 `listObjectVersions` 分页与按 `versionId` 批量删除）：
  - `deleteWorkspaceDeletesAllVersionsAndDeleteMarkersAcrossPages`（Review Focus）：模拟多页版本对象和删除标记，断言全部分页删净且不影响其他用户/会话前缀及 `sandbox/` 前缀。
- `SandboxWorkspaceCleanerTest` & `ConversationSessionServiceTest`：
  - 挂载状态为 `ACTIVE` 或 `RECOVERY_REQUIRED` 时抛出 `AccountException(409, "WORKSPACE_LOCKED", ...)`，且 Postgres 会话记录不被删除。
  - MinIO 删除报错时抛出 `AccountException(503, "WORKSPACE_CLEANUP_FAILED", ...)`，且 Postgres 会话记录不被删除。
  - 挂载状态为 `FREE` 且 MinIO 清空成功时，删除 Postgres 会话记录。

- [ ] **Step 2: 运行测试确认失败**

Run: `mvn -pl backend/app -am "-Dtest=RunPythonToolTest,SandboxServiceTest,SandboxFileStoreTest,SandboxWorkspaceCleanerTest,ConversationSessionServiceTest" test`
Expected: FAIL。

- [ ] **Step 3: 实现 `RunPythonTool`、`SandboxService`、`SandboxFileStore.deleteWorkspace`、`SandboxWorkspaceCleaner` 与 `ConversationSessionService` 集成**

- `RunPythonTool`：校验登录态与 `AgentTool.SESSION_ID`（正则 `[a-zA-Z0-9_-]{1,100}`），更新工具描述并调用 `executor.execute(account.userId(), sessionId, code)`。
- `SandboxService`：严格按“签发凭证 → 挂载 → 执行容器（容器退出后停止）→ `unmount` 校验回写 → 列举产物”编排；`finally` 中保证已挂载的 `runId` 必执行一次 `unmount`（若主流程已成功则 `unmount` 失败也必须使整个调用失败），失败时仅清理 `sandbox/{userId}/{runId}/`。
- `SandboxFileStore.deleteWorkspace`：循环调用 `listObjectVersions`（传递 `keyMarker`/`versionIdMarker`），将 `versions()` 与 `deleteMarkers()` 合并分批（每批最多 1000 个）调用 `deleteObjects`。
- `SandboxWorkspaceCleaner`（`@ConditionalOnProperty(prefix = "app.sandbox", name = "enabled", havingValue = "true")`）：先调 `mountClient.sessionStatus`，非 `FREE` 抛 `409 WORKSPACE_LOCKED`；再调 `fileStore.deleteWorkspace`，失败抛 `503 WORKSPACE_CLEANUP_FAILED`。
- `ConversationSessionService`：通过 `ObjectProvider<SandboxWorkspaceCleaner>` 可选注入，在 `deleteIdleConversation` 校验无活动 Run 与无 `COMMIT_PENDING` 后、删除会话行前调用 `cleaner.cleanBeforeSessionDelete(userId, sessionId)`。

- [ ] **Step 4: 运行后端沙箱与会话全部测试确认通过**

Run: `mvn -pl backend/app -am "-Dtest=*Sandbox*Test,DockerPythonJobRunnerTest,RunPythonToolTest,ConversationSessionServiceTest" "-Dsurefire.failIfNoSpecifiedTests=false" test`
Expected: PASS。

- [ ] **Step 5: 提交改动**

```bash
git add backend/tool/ backend/app/
git commit -m "feat(sandbox): wire session workspace mount, STS credentials, and sync session cleanup"
```

---

### Task 7: 更新本地 MinIO IAM 初始化、部署文档与真实环境端到端测试

**Files:**
- Modify: `deploy/docker-sandbox/init_minio.py`
- Modify: `deploy/docker-sandbox/docker-compose.minio.yml`
- Modify: `deploy/docker-sandbox/README.md`
- Create: `backend/app/src/test/java/com/dataagent/sandbox/WorkspaceSandboxIT.java`

**Interfaces:**
- Consumes: `deploy/docker-sandbox/docker-compose.minio.yml`, `sandbox/mount-service/`, Java `SandboxService`, `SandboxWorkspaceCleaner`.
- Produces: 可一键初始化非 root MinIO IAM 用户（后端服务账号 + STS 签发账号）与策略的开发环境、更新后的部署与运维手册、以及真实 Docker + MinIO + 挂载服务的端到端验收测试 `WorkspaceSandboxIT`。

- [ ] **Step 1: 更新 `deploy/docker-sandbox/init_minio.py` 与 `docker-compose.minio.yml`**

在开发 Compose 初始化流程中（可通过 `minio/mc` 容器或 `init_minio.py`）创建两个非 root IAM 用户与最小权限策略：
- 后端服务账号（`sandbox-backend`）：允许读写/列举/删除 `data-agent-exports` 桶内 `sandbox/*` 与 `*/*/workspaces/*`（含版本删除权限 `s3:ListBucketVersions`、`s3:DeleteObjectVersion`）。
- STS 签发账号（`sandbox-sts-issuer`）：允许对 `data-agent-exports` 执行工作区对象操作、上传操作及 `s3:GetBucketLocation`，供 Java 后端调用 `AssumeRole` 并用内联会话策略收窄到单会话/单运行前缀。
- 保留 `sandbox-output-7d` 仅作用于 `sandbox/` 前缀（确认不影响 `*/*/workspaces/`）。

- [ ] **Step 2: 更新 `deploy/docker-sandbox/README.md`**

补充：
- 宿主机安装 `rclone`、启用 FUSE `user_allow_other`、部署 `sandbox/mount-service/`（专用非 root 用户、mTLS 证书、systemd 示例）的步骤；
- 在真实环境验证 `rclone` 版本权限、空前缀和 `rclone rc` 回写检查的验证命令；
- 新增 `APP_SANDBOX_MOUNT_*` 与 `APP_SANDBOX_STORAGE_STS_*` 环境变量说明；
- 补充 `cli.py inspect / flush / unlock` 运维恢复操作说明与 `WorkspaceSandboxIT` 运行命令。

- [ ] **Step 3: 编写端到端验收测试 `WorkspaceSandboxIT`**

在 `backend/app/src/test/java/com/dataagent/sandbox/WorkspaceSandboxIT.java` 中（仅在显式设置 `SANDBOX_TEST_MOUNT_ENDPOINT` 等环境变量时启用，与现有 `OneShotSandboxIT` 风格一致）覆盖设计文档全部验收项：
- 同会话连续执行两次 `run_python`：第一次写 `/workspace/report.csv` 与 `/work/output/out.txt`，第二次立即读取 `report.csv` 并修改；验证历史下载链接内容保持不变。
- 覆盖/删除 `/workspace` 文件后抛异常，第三次执行可观察到已生效改动。
- 不同用户同名 `sessionId`、同用户不同 `sessionId` 互不可见；直接用签发的 STS 凭证跨前缀列举/读取/覆盖/删除均被 MinIO 拒绝；检查容器内无 `S3_*` 环境变量、无网络、无 Docker socket。
- 会话删除同步清理验证：删除空闲会话后 MinIO 中 `{userId}/{sessionId}/workspaces/` 下所有对象和版本清空。

- [ ] **Step 4: 运行全量单元测试与编译验证**

Run: `mvn -pl backend/app -am "-Dtest=*Sandbox*Test,DockerPythonJobRunnerTest,RunPythonToolTest,ConversationSessionServiceTest" "-Dsurefire.failIfNoSpecifiedTests=false" test`
Run: `python -m unittest discover -s sandbox/python-runner/tests -v`
Run: `python -m unittest discover -s sandbox/mount-service/tests -v`
Expected: 全部单元测试 PASS，无编译或 `AGENTS.md` 规范违规。

- [ ] **Step 5: 提交改动**

```bash
git add deploy/docker-sandbox/ backend/app/src/test/java/com/dataagent/sandbox/WorkspaceSandboxIT.java
git commit -m "feat(sandbox): add MinIO IAM bootstrap, mount-service docs, and workspace E2E IT"
```
