# K8s 分布式沙箱生成百万～千万级 Excel 设计方案

- 日期：2026-12-11
- 状态：已确认
- 适用仓库：`agent`（Spring Boot 4.2.0 + Spring AI 2.1.0 + 自研 `ReactAgent` + React 前端）
- 外部依赖：现有 `metric-platform`（**本期不修改**，复用现有查询接口）、S3 兼容对象存储（生产 OSS/S3，本地 MinIO）、Kubernetes 集群（生产 K8s，本地轻量 K8s）

---

## 1. 背景与目标（Intent & Why）

当前数据助手已支持通过 `query_metrics` / `query_sql` 查询 StarRocks 指标与明细，但仅支持同步返回小规模 JSON（`limit <= 10000`），且尚无文件产物持久化与下载链路。

本次需求旨在**不改造现有 `metric-platform`** 的前提下，在分布式 Kubernetes 架构中支持由 Agent 生成大规模（百万至千万行级）Excel 文档并安全产出给用户。设计借鉴了 Spring AI Alibaba 2.1.x / `agentscope-runtime` 的沙箱分层思想（`SandboxService` 生命周期管理 + 按 `(userId, sessionId)` 隔离 + 工作区挂载 + Tool 封装），并针对本项目技术栈（Spring Boot 4.2 + Jackson 3 + 自研 `ReactAgent`）做了最简云原生落地。

### 核心业务原则
1. **计算与排版分离**：所有过滤、关联、聚合与指标口径计算全部通过 SQL / 指标查询在 StarRocks 完成；Python 沙箱**只做排版与文件写出，不做二次计算**。
2. **控制面与数据面分离**：大结果集不经过大模型上下文；由 Agent 后端异步分批拉取并流式落盘到对象存储，再由一次性 K8s `Job` 沙箱流式排版生成最终产物。
3. **K8s 原生、本地与线上一致**：不使用 `docker.sock` / DinD，统一通过 K8s `Job` 编排一次性隔离 Pod；本地开发采用本机轻量 K8s（OrbStack / Docker Desktop K8s / `kind`）+ MinIO，只维护一套运行时代码。

---

## 2. 目标、非目标与红线（Goals, Non-Goals & Anti-Goals）

### Goals
- **零侵入 `metric-platform`**：复用现有 `/api/v1/assets`、`/api/dbt/builds/{buildId}/sql-queries` 与 `/api/dbt/builds/{buildId}/queries` 接口，以及 `AccountService` 中已加密存储的用户 `platformToken`。
- 异步导出不阻塞当前 SSE 对话流；后台分批拉数流式写入对象存储（CSV），避免撑爆 Agent JVM 内存。
- 支持 Agent 生成调用预置流式 SDK（`agent_excel_sdk`）的 Python 排版脚本，在隔离的 K8s `Job` 中流式写出带格式的 `.xlsx`；超过单文件 1,000,000 行自动分片并打包为 `.zip`。
- 后端对沙箱产物做完整性校验（`manifest.json` 路径防穿越 + 核对总行数与拉取行数一致）。
- 产物持久化至对象存储，PostgreSQL 记录 `(userId, sessionId)` 归属与过期时间，支持跨副本无状态鉴权下载。

### Non-Goals
- 本期不修改 `metric-platform` 代码，不新增平台侧异步导出接口。
- 不支持交互式长驻容器（Jupyter / BrowserSandbox）或 `kubectl exec` 进容器执行命令。
- 不直接引入 `spring-ai-alibaba-sandbox-tool`（规避 Spring Boot 3 / Jackson 2 依赖冲突与两套 `ReactAgent` 重叠）。
- 不做在线 Excel 预览编辑器，仅提供异步任务进度卡片与文件下载。

### Anti-Goals
- **禁止挂载 `/var/run/docker.sock` 或使用特权 DinD 容器**。
- **禁止将数据库凭证、用户 `platformToken` 或对象存储密钥注入运行 Python 脚本的主容器**。
- **禁止将容器文件系统作为最终产物存储**；Pod 销毁后用户必须仍能正常下载。
- **禁止在 Agent JVM 或 Python 沙箱中使用全量内存加载模式处理大表**（如 `pandas.read_csv` 全量读 + `openpyxl` 默认 DOM 模式）。

---

## 3. 工程约束与已知边界（Constraints）

1. **不改 `metric-platform` 下的千万级取数边界（重要）**：
   - 导出链路**去掉工具侧原有的 `limit <= 10000` 约束**，直接复用 `/api/dbt/builds/{buildId}/sql-queries`（和 `/queries`），但必须把 HTTP 读取从原有的 `BodyHandlers.ofString() + readTree()` 改为 **`BodyHandlers.ofInputStream()` + Jackson 流式 `JsonParser`**，边读响应流边写 S3/MinIO CSV，避免千万行 JSON 把 Agent JVM 内存打爆 OOM，同时使用导出专用的长超时配置。
   - 对话预览用的 `query_sql` / `query_metrics` 仍控制返回给大模型上下文的行数，防止撑爆模型 Token。
   - 若 `metric-platform` 服务端自身对单次查询仍有行数上限或超时限制，保留可选的**游标键（`KEYSET`）/ 分区值（`PARTITION`）分批模式**作为兜底（严禁深 `OFFSET`）。同时后端抽象 `DataExporter` 接口，未来如需切换到平台原生异步导出或 StarRocks 流式通道，上层沙箱、存储与前端零改动。
2. **Excel 格式物理上限**：单个 `.xlsx` Worksheet 最多 `1,048,576` 行，默认按 `1,000,000` 行分片并打包 `.zip`。
3. **项目技术栈与编码规范**：
   - Java 17、Spring Boot 4.2.0、Spring AI 2.1.0、Jackson 3（`tools.jackson`）、PostgreSQL + Flyway（最新 `V26`，本次新增 `V27`）、MyBatis。
   - 编码规范：禁止防御性编程、直白表达业务目的与逻辑、**禁止使用 `var` 声明 Java 变量**。
4. **分布式多副本无状态**：任务状态落 PostgreSQL，数据与产物落对象存储，任意副本可推进任务与响应下载。

---

## 4. 方案对比与选型（Approaches）

| 维度 | 选定方案 | 放弃的备选方案 | 选型理由 |
|---|---|---|---|
| **沙箱运行时** | 复刻 Alibaba 分层自研轻量 `KubernetesJobSandboxRunner`（K8s 原生 `Job`） | ① 引入 `spring-ai-alibaba-sandbox-tool`（冲突）<br>② 独立部署 Alibaba Sandbox Manager（运维重） | 零依赖冲突、无额外微服务、最贴合异步大文件导出 |
| **本地开发模式** | 方式 2：本机轻量 K8s（OrbStack / Docker Desktop K8s / `kind`）+ MinIO | 方式 1：额外维护一套 `DockerSandboxRuntime` | 只维护一套 K8s 实现，本地与线上 100% 同链路 |
| **数据获取方式** | 不改 `metric-platform`，抽象 `DataExporter`（本期实现分批/切片调现有查询接口流式写 S3） | 改造 `metric-platform` 新增异步导出接口 | 零跨团队依赖、可立即独立交付；通过接口抽象保留后续升级空间 |
| **排版约束方式** | 选项 A：允许 LLM 写基于 `agent_excel_sdk` 的 `format.py` + Prompt 约束 + 产物行数/路径校验 | 选项 B：纯声明式 JSON 排版配置 | 保留 Python 排版灵活度，同时靠 SDK 兜底流式写与 OOM 风险 |
| **K8s 隔离方式** | 最简方案：单 Job Pod + `emptyDir` + 单个预置静态 S3 Secret（仅挂 Init/Uploader）+ 基础 `NetworkPolicy` | 动态按 Job 签发 STS / RWX PVC 双阶段 Job | 配置最少、本地 MinIO 与线上完全一致、无 `secrets` RBAC 负担 |

---

## 5. 整体架构与端到端流程（Architecture）

```text
用户浏览器 (React)
   │  1. 对话请求 (SSE) / 轮询进度 / 点击下载
   ▼
Agent Backend Deployment (多副本, 无状态)
   ├── [Tool: export_excel]
   │     ├── 从 ToolContext 取 (userId, sessionId)，复用 AccountService.platformToken(userId)
   │     ├── 同步核对 deployedAsset (environmentId + expectedBuildId -> buildId)
   │     ├── 写入 PostgreSQL: export_jobs (status = PENDING)
   │     └── 立即返回 { jobId, status: "PENDING" } 给模型与前端 (不阻塞 SSE)
   │
   ├── [异步编排器 ExportJobOrchestrator] (多副本通过 Postgres 行锁/租约抢占推进)
   │     ├── 阶段 1 (DataExporter):
   │     │     status: PENDING ──▶ EXPORTING_DATA
   │     │     按 userId 解密 platformToken，按切片/游标分批调 metric-platform 现有接口
   │     │     边拉边流式写 S3: raw/{jobId}/part-0001.csv ... + schema.json，记录 exportedRowCount
   │     │
   │     ├── 阶段 2 (SandboxRunner):
   │     │     将 formatScript 写入 S3: scripts/{jobId}/format.py
   │     │     调 K8s API 在 Namespace `agent-sandbox` 创建 Job
   │     │     status: EXPORTING_DATA ──▶ FORMATTING
   │     │
   │     └── 阶段 3 (状态同步与校验):
   │           ├── Job Succeeded ──▶ 读取 S3: output/{jobId}/manifest.json
   │           │                     校验路径安全 + 核对 manifest.rowCount == exportedRowCount
   │           │                     更新 export_jobs: SUCCEEDED (文件名/大小/行数/objectKey/过期时间)
   │           └── Job Failed    ──▶ 调 K8s API 读 pods/log 尾部日志
   │                                 更新 export_jobs: FAILED (error_message)
   │
   └── [ExportController]
         ├── GET /api/exports/{jobId}          ──▶ 校验 userId，返回状态/行数/大小/错误
         └── GET /api/exports/{jobId}/download ──▶ 校验 userId & 未过期，从 S3 流式转发或签发下载链接

Namespace: agent-sandbox (单预置静态 S3 Secret)
   └── [K8s Job Pod: excel-export-{jobId}]  (共享 emptyDir: /work)
         ├── InitContainer (storage-fetcher):
         │     挂载预置 S3 Secret，仅拉取 raw/{jobId}/* 到 /work/input/、scripts/{jobId}/format.py 到 /work/script/
         ├── MainContainer (python-formatter):
         │     • 挂载 /work/input (RO), /work/script (RO), /work/output (RW)
         │     • 零 Secret、零环境变量凭证、automountServiceAccountToken: false、非 root、只读根文件系统
         │     • 入口脚本 entrypoint.sh: 执行 python /work/script/format.py，trap EXIT 写出 /work/output/_STATUS
         └── Uploader (storage-uploader):
               挂载预置 S3 Secret，轮询等待 /work/output/_STATUS：
               • 若为 OK：仅上传 /work/output/ 产物与 manifest.json 至 S3 output/{jobId}/ 后退出 0
               • 若为 FAILED：直接退出 0（不死等超时，Job 最终状态由 MainContainer 退出码决定）
```

---

## 6. 核心模块详细设计

### 6.1 数据拉取层（`DataExporter` + 现有查询工具 `mode` 扩展，不改 `metric-platform`）

将现有 [AbstractDeployedQueryTool](file:///Users/xunbao/IdeaProjects/agent-root/agent/backend/tool/src/main/java/com/dataagent/tool/metric/AbstractDeployedQueryTool.java) 中的 HTTP 查询逻辑抽离为共享的 `DeployedQueryClient`，并按 `mode` 区分普通查询与全量导出查询：

- **工具层 `mode` 语义**：
  - `query_sql` 新增 `mode` 字段：
    - `mode = "PREVIEW"`（默认，普通查询）：保留 `limit` 约束（默认 `1000`，**上限调整为 `100000`**），同步返回 JSON 给大模型上下文。
    - `mode = "FULL_QUERY"`（全量查询）：**去掉 `limit` 约束**，不将结果返回给大模型上下文，而是走流式落盘到 S3/MinIO（供后续沙箱排版使用）。
  - `query_metrics` 复用现有 `mode` 字段（原为 `"QUERY" | "EXPLAIN"`），扩展支持 `"FULL_QUERY"`：普通 `"QUERY"` 保留 `limit` 约束（上限 `100000`），`"FULL_QUERY"` 去掉 `limit` 约束并走流式落盘。
- **`DataExporter` 默认实现（`MetricPlatformStreamingDataExporter`）**：
  - **鉴权与版本核对**：调用现有 `AccountService.platformToken(job.getUserId())` 获取解密后的用户平台令牌，复用 `/api/dbt/builds/{buildId}/sql-queries` 与 `/api/dbt/builds/{buildId}/queries`。
  - **流式 HTTP 解析 + 流式写 S3**：在 `FULL_QUERY` 模式下不使用 `BodyHandlers.ofString()` 全量读进内存，而是使用 `HttpResponse.BodyHandlers.ofInputStream()` + Jackson 流式 `JsonParser` 逐行解析返回 JSON，直接流式写入 S3 分段上传流（`MultipartUpload`），每写满一定体积（如 100MB）切一个 `part-xxxx.csv`，JVM 堆内存占用保持恒定，并配置导出专用长超时（如 30 分钟）。拉取结束时写出 `raw/{jobId}/schema.json` 并把 `exportedRowCount` 更新回 `export_jobs`。
  - **支持的拉取策略**：
    1. **单次流式直拉（`SINGLE`，默认）**：直接以 `FULL_QUERY` 模式（不加 `limit` 上限）拉取并流式落盘 CSV。
    2. **游标键分批（`KEYSET`，可选兜底）** / **分区值切片（`PARTITION`，可选兜底）**：若 `metric-platform` 服务端自身对单次查询有行数或超时限制，可自动或显式切分批次顺序写入 CSV。

### 6.2 Agent 工具（`export_excel`）与提示词约定

在 `backend/tool` 新增 `ExportExcelTool`（实现 `ToolCallback`）：
- **系统提示词约束**：
  1. 调用 `export_excel` 前，必须先用 `query_sql`（`mode = "PREVIEW"`）/ `query_metrics`（`mode = "QUERY"`）小样本（如 `limit: 20`）确认 SQL 语法、列名与口径。
  2. 导出默认走 `SINGLE`（底层以 `FULL_QUERY` 无 `limit` 流式拉取）；仅当平台侧单次查询受限或需要分段拉取时，才使用 `KEYSET` 或 `PARTITION` 兜底，禁止使用深 `OFFSET`。
  3. 所有计算与过滤必须在 SQL 中完成；`formatScript` 只能调用 `agent_excel_sdk` 做排版，禁止修改数值或新增计算列。
- **输入参数 Schema**：
  - `environmentId`（必填，UUID）、`expectedBuildId`（必填，来自前置小样本查询）
  - `sourceType`（`"SQL"` 或 `"METRIC"`）、`sql` / `metricQuery`
  - `fetchMode`（`"SINGLE"` / `"KEYSET"` / `"PARTITION"`）及对应参数（`cursorColumn` 或 `sliceValues`）
  - `fileName`（必填，业务文件名，如 `2026Q4_销售明细.xlsx`）
  - `formatScript`（必填，调用 `agent_excel_sdk` 的 Python 排版脚本）
- **同步执行与返回**：
  1. 从 `ToolContext` 取 `AccountToolContext` 与 `sessionId`；
  2. 同步调 `/api/v1/assets` 核对 `environmentId` 与 `expectedBuildId`（校验失败直接报错给模型，不创建脏任务）；
  3. 写入 `export_jobs`（`PENDING`），立即返回：
     ```json
     {
       "jobId": "exp_0195a3...",
       "status": "PENDING",
       "fileName": "2026Q4_销售明细.xlsx",
       "message": "导出任务已提交，数据拉取与排版将在后台异步执行，完成后可在下方卡片下载。"
     }
     ```

### 6.3 Python 沙箱镜像与预置流式排版 SDK

沙箱镜像 `data-agent/excel-sandbox:latest` 基于 `python:3.12-slim`，内置 `xlsxwriter` 与只读安装的 `agent_excel_sdk`：
- **流式写与自动分片**：基于 `xlsxwriter(constant_memory=True)` 流式读写 `/work/input/part-*.csv`，总行数 ≤ `1,000,000` 产出单个 `.xlsx`，超过 `1,000,000` 行自动拆分为多个 `.xlsx` 并流式打包为 `.zip`。
- **排版与美化能力**：
  - **内置视觉主题（Theme）**：预置 `business_blue`（商务蓝）、`minimal_slate`（极简灰）、`finance`（财务报表风）等高颜值主题，统一中文字体、表头配色、行高留白、细灰边框、隔行斑马纹、网格线开关与默认对齐规则（文本左对齐、数字右对齐、日期居中）；`format.py` 可直接选主题并按需局部覆盖。
  - **报表标题与说明区**：支持在表头上方渲染大标题、副标题、筛选条件、导出时间与指标口径说明（支持合并单元格）。
  - **智能列宽估算**：正式流式写表前自动预扫描前 1,000 行样例（结合中文字符宽度系数与表头长度）估算合理列宽，避免 `###` 截断，同时允许 `format.py` 显式覆盖。
  - **精细格式与条件格式**：支持列标题重命名、数字/货币/百分比/日期/文本（`@` 防长编号变科学计数法）格式、冻结窗格、自动筛选、列顺序与隐藏，以及条件格式（负值标红、超阈值高亮、数据条、热力色阶）。
  - **多 Sheet 与图表**：支持“汇总概览 Sheet（可含合并单元格与原生柱状图/折线图）+ 百万级流式明细 Sheet”的组合排版。
- **退出状态信号与清单**：
  - 入口脚本 `entrypoint.sh` 运行 `python /work/script/format.py`，通过 `trap` 在退出时原子写入 `/work/output/_STATUS`（内容为 `OK` 或 `FAILED:<exitCode>`），确保同 Pod 的 `Uploader` 在主容器崩溃/OOM 时立刻退出、不挂起超时。
  - `agent_excel_sdk` 正常结束时自动写出 `/work/output/manifest.json`（含 `artifactFileName`、`isZip`、`partCount`、`rowCount`、`fileSizeBytes`）。
- **后端产物完整性校验**：`ExportJobOrchestrator` 在 `Job` 成功后读取 `manifest.json`，强制校验：
  1. `artifactFileName` 为单层合法文件名（禁止 `..` 或路径分隔符）；
  2. `manifest.rowCount == job.exportedRowCount`（如不一致标记为 `FAILED`，提示排版脚本输出行数与查询数据不匹配）。

### 6.4 K8s `Job` 沙箱规格（最简安全基线）

- **Namespace**：`agent-sandbox`。
- **凭据配置**：在 `agent-sandbox` 中预先创建一个静态 Secret `sandbox-s3-credentials`（仅含对象存储读写凭证），**只挂载给受控的 `InitContainer` 和 `Uploader` 镜像**；`MainContainer` 不挂载任何 Secret、无任何凭证环境变量、`automountServiceAccountToken: false`。
- **网络与容器安全**：
  - `NetworkPolicy`：仅放行 `agent-sandbox` Pod 访问对象存储 S3/MinIO 端点，阻断访问业务数据库、`metric-platform`、K8s API 与公网（本地 K8s 可选关闭或仅放行 MinIO）。
  - `MainContainer`：`runAsNonRoot: true`、`readOnlyRootFilesystem: true`、`allowPrivilegeEscalation: false`、`capabilities.drop: ["ALL"]`；资源限额默认 `cpu: 2`、`memory: 2Gi`、`ephemeral-storage: 20Gi`（可配置）。
  - `Job` 参数：`backoffLimit: 0`、`activeDeadlineSeconds: 1800`、`ttlSecondsAfterFinished: 600`。
- **RBAC 最小权限**：Agent Backend 的 `ServiceAccount` 仅在 `agent-sandbox` 内拥有 `batch/jobs`（`create/get/list/watch/delete`）、`pods`（`get/list`）、`pods/log`（`get`）；**不需要 `secrets` 或 `pods/exec` 权限**。

### 6.5 PostgreSQL 持久化与多副本编排

新增 Flyway 迁移 `V27__excel_export_job.sql`，创建 `export_jobs` 表：
- 主键与归属：`id`、`user_id`、`session_id`、`tool_call_id`
- 状态与进度：`status`（`PENDING` / `EXPORTING_DATA` / `FORMATTING` / `SUCCEEDED` / `FAILED` / `EXPIRED`）、`exported_row_count`、`error_message`
- 查询与构建：`source_type`、`environment_id`、`build_id`、`fetch_mode`、`query_payload_json`（JSONB）
- 沙箱与产物：`k8s_job_name`、`raw_prefix`、`format_script_key`、`output_object_key`、`file_name`、`row_count`、`file_size_bytes`、`part_count`
- 分布式租约与过期：`lease_owner`、`lease_until`、`created_at`、`updated_at`、`expires_at`（默认 7 天）

多副本推进：各 Agent Backend 副本定时以 `FOR UPDATE SKIP LOCKED` 抢占未终态且租约已过期的任务，按状态机推进；另由定时清理任务删除过期任务在 S3 下的 `raw/`、`scripts/`、`output/` 对象并置为 `EXPIRED`。

### 6.6 后端 API 与前端交互

- **后端 `ExportController`（`/api/exports`）**：
  - `GET /api/exports/{jobId}`：校验 `AccountPrincipal.userId()`，返回任务状态、已拉取行数、最终文件名/大小/行数、错误信息。
  - `GET /api/exports/{jobId}/download`：校验 `userId` 且状态为 `SUCCEEDED` 未过期，默认从 S3 流式转发下载（`StreamingResponseBody` + `Content-Disposition: attachment`），预留配置支持 302 跳转短时预签名 URL。
- **前端**：复用现有 `AgentToolCall` 渲染链路，识别 `tool.name === 'export_excel'` 渲染专属导出卡片，未终态每 3 秒轮询 `GET /api/exports/{jobId}`，完成后展示行数、大小与下载按钮；历史会话刷新后直接按持久化 `jobId` 恢复状态。

### 6.7 本地 K8s 开发与联调环境（方式 2）

提供 `deploy/local-k8s/` 一键脚手架（适配 OrbStack / Docker Desktop K8s / `kind`）：
1. 本地拉起 PostgreSQL + MinIO（自动初始化 `data-agent-exports` bucket）；
2. 构建并加载 `data-agent/excel-sandbox:latest` 镜像到本机 K8s；
3. 应用 `agent-sandbox` Namespace、静态 MinIO Secret 与 RBAC YAML；
4. 本地 Spring Boot 应用配置 `kubeconfig` 与 MinIO endpoint，直接跑通与生产一致的 `KubernetesJobSandboxRunner` 全链路。

---

## 7. 决策归属与留给实现阶段的事项

### 用户已确认的核心决策
- **不修改 `metric-platform`**，由 Agent 后端负责查询拉数与导出。
- **允许 LLM 生成调用 `agent_excel_sdk` 的 Python 排版脚本（选项 A）**，不做二次计算。
- **最简 K8s 隔离方式**：单 Job Pod + `emptyDir` + 预置静态 S3 Secret（仅挂 Init/Uploader），统一使用 K8s `Job`（本地通过轻量 K8s + MinIO 模拟）。

### 设计中做的默认工程决策（请审阅确认）
1. **异步鉴权**：复用现有 `AccountService.platformToken(userId)` 解密令牌，不在 `export_jobs` 重复存令牌。
2. **防止 Uploader 崩溃死等**：通过 `entrypoint.sh` 的 `trap EXIT` 写 `/work/output/_STATUS`，主容器异常退出时 Uploader 立刻结束，不依赖 K8s 1.28+ Native Sidecar。
3. **产物完整性校验**：后端校验 `manifest.json` 文件名防路径穿越，并核对 `manifest.rowCount == exportedRowCount`。
4. **分片与保留默认值**：单 `.xlsx` 上限 1,000,000 行（超出自动打包 `.zip`）；产物保留 7 天自动清理；失败不静默重试（`backoffLimit: 0`）。
5. **拉数接口抽象**：抽象 `DataExporter` 接口，本期用 `MetricPlatformBatchDataExporter`（支持 `SINGLE` / `KEYSET` / `PARTITION`），未来如需极致千万级吞吐可无缝替换底层实现。

### 留给实现阶段（Builder）决定的细节
- Fabric8 vs 官方 Kubernetes Java Client 具体选型。
- `ExportJobOrchestrator` 轮询间隔、租约时长、并发度与 S3 分段上传阈值默认值。
- `agent_excel_sdk` 内部样式字段细节与单元测试样例。
- 前端导出任务卡片的视觉样式细节。
