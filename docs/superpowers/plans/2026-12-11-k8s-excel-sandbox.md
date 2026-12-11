# K8s Distributed Excel Sandbox Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Build a distributed Kubernetes `Job` sandbox pipeline that streams large query results (up to millions/tens of millions of rows) from the existing `metric-platform` without modifying it, formats styled `.xlsx` / `.zip` workbooks in an isolated Python sandbox, and serves authenticated downloads in the chat UI.

**Architecture:** Extract a shared `DeployedQueryClient` supporting `mode=FULL_QUERY` streaming HTTP parsing into S3/MinIO CSV parts, orchestrate asynchronous export jobs via PostgreSQL (`FOR UPDATE SKIP LOCKED` lease) across stateless Agent Backend replicas, launch one-shot K8s `Job` pods in `agent-sandbox` with a pre-installed `agent_excel_sdk` (`xlsxwriter` `constant_memory=True`), and render polling download cards in the existing React tool-call UI.

**Tech Stack:** Java 17, Spring Boot 4.2.0, Spring AI 2.1.0, Jackson 3 (`tools.jackson`), MyBatis-Plus, PostgreSQL + Flyway (`V27`), AWS SDK v2 S3 (MinIO / OSS), Fabric8 Kubernetes Client, Python 3.12 + `xlsxwriter`, React + TypeScript (Vite).

**Spec:** [docs/superpowers/specs/2026-12-11-k8s-excel-sandbox-design.md](file:///Users/xunbao/IdeaProjects/agent-root/agent/docs/superpowers/specs/2026-12-11-k8s-excel-sandbox-design.md)

## Global Constraints

- Java 17, Spring Boot 4.2.0, Spring AI 2.1.0, Jackson 3 (`tools.jackson`), MyBatis-Plus (`BaseEntity` audit + soft-delete columns), Flyway migration `V27`.
- Coding rules from `AGENTS.md`: **no `var` keyword in Java**, no defensive programming, express business intent and logic directly and clearly.
- Do NOT modify `metric-platform`; reuse `/api/v1/assets`, `/api/dbt/builds/{buildId}/sql-queries`, `/api/dbt/builds/{buildId}/queries`, and `AccountService.platformToken(UUID)`.
- Normal query `limit` upper bound is `100000`; full-export mode is named `FULL_QUERY` (no `limit` cap, streaming to S3/MinIO, never dumped into LLM context).
- Never mount `/var/run/docker.sock`, never use DinD, never use `pods/exec`, never grant `secrets` RBAC to Agent Backend, and never mount any credentials or ServiceAccount token into the Python `MainContainer`.
- Single `.xlsx` split threshold is `1,000,000` rows (auto-split into multiple `.xlsx` files packaged as `.zip` above threshold); retention is 7 days; K8s `Job` uses `backoffLimit: 0`, `activeDeadlineSeconds: 1800`, `ttlSecondsAfterFinished: 600`.
- Local development uses local K8s (OrbStack / Docker Desktop K8s / `kind`) + local MinIO with the exact same `KubernetesJobSandboxRunner` (no separate Docker sandbox runtime).

## Review Focus

- **Forged `manifest.json` path traversal or row-count tampering:** If `manifest.json` contains `../` in `artifactFileName` or a `rowCount` differing from `exportedRowCount`, `ExportJobOrchestrator` must fail the job and never mark it downloadable (pinned in Task 6).
- **`MainContainer` crash/OOM hanging `Uploader`:** If `format.py` crashes before writing output, `entrypoint.sh` must write `FAILED:<code>` to `_STATUS` so `Uploader` exits immediately instead of hanging until `activeDeadlineSeconds` (pinned in Task 4).
- **Cross-user export access & expired download:** Requests to `GET /api/exports/{jobId}` or `/download` from another `userId` must return `404`, and expired jobs must return `410` (pinned in Task 7).
- **CJK filenames & long numeric IDs:** Chinese filenames like `2026Q4_销售明细.xlsx` must download cleanly via RFC 5987 `Content-Disposition`, and `agent_excel_sdk` must preserve string/ID columns (`@`) and estimate CJK column width without truncation (pinned in Tasks 4 & 7).
- **Multi-replica duplicate Job submission:** Concurrent orchestrator polls must use `FOR UPDATE SKIP LOCKED` + lease expiration so at most one replica claims and advances a job at a time (pinned in Task 1).

---

## File Structure Overview

- **Model (`backend/model`)**: `ExportJobStatus`, `ExportFetchMode`, `ExportSourceType`, `ExportJobRecord`, `ExportJobView`.
- **Persistence (`backend/persistence`)**: `V27__excel_export_job.sql`, `ExportJobEntity`, `ExportJobMapper`, `ExportJobPersistenceService`.
- **Storage & Query (`backend/tool`, `backend/app`)**: `ExportObjectStore`, `S3ExportObjectStore`, `StreamingCsvPartWriter`, `DeployedQueryClient`, updated `QuerySqlTool` / `QueryMetricsTool` + JSON schemas, `DataExporter`, `MetricPlatformStreamingDataExporter`, `ExportExcelTool` + schema.
- **Sandbox Image (`sandbox/excel-formatter`)**: `Dockerfile`, `entrypoint.sh`, `storage_helper.py`, `agent_excel_sdk/{__init__.py,themes.py,pipeline.py}`, `tests/test_pipeline.py`.
- **K8s Runner & Orchestration (`backend/app`)**: `SandboxK8sProperties`, `ExportStorageProperties`, `SandboxJobRunner`, `KubernetesJobSandboxRunner`, `ExportJobOrchestrator`, `ExportExpirationCleaner`, `ExportController`, `ExportConfiguration`.
- **Frontend (`frontend/src`)**: `ExportTaskCard.tsx`, updates in `api.ts` and `App.tsx`.
- **Local K8s Scaffold (`deploy/local-k8s`)**: `docker-compose.minio.yml`, `namespace-and-rbac.yaml`, `network-policy.yaml`, `README.md`.

---

### Task 1: Export Job Domain Models & PostgreSQL Persistence (`V27`)

**Files:**
- Create: `backend/model/src/main/java/com/dataagent/model/export/ExportJobStatus.java`
- Create: `backend/model/src/main/java/com/dataagent/model/export/ExportFetchMode.java`
- Create: `backend/model/src/main/java/com/dataagent/model/export/ExportSourceType.java`
- Create: `backend/model/src/main/java/com/dataagent/model/export/ExportJobView.java`
- Create: `backend/persistence/src/main/resources/db/migration/V27__excel_export_job.sql`
- Create: `backend/persistence/src/main/java/com/dataagent/persistence/entity/ExportJobEntity.java`
- Create: `backend/persistence/src/main/java/com/dataagent/persistence/mapper/ExportJobMapper.java`
- Create: `backend/persistence/src/main/java/com/dataagent/persistence/service/ExportJobPersistenceService.java`
- Test: `backend/persistence/src/test/java/com/dataagent/persistence/service/ExportJobPersistenceServiceTest.java`

**Interfaces:**
- Consumes: `BaseEntity` (`backend/persistence/.../entity/BaseEntity.java`), `JsonbTypeHandler`, `UuidTypeHandler`
- Produces:
  - `ExportJobStatus` enum: `PENDING`, `EXPORTING_DATA`, `FORMATTING`, `SUCCEEDED`, `FAILED`, `EXPIRED`
  - `ExportFetchMode` enum: `SINGLE`, `KEYSET`, `PARTITION`
  - `ExportSourceType` enum: `SQL`, `METRIC`
  - `ExportJobView` record: `(UUID id, ExportJobStatus status, String fileName, Long exportedRowCount, Long rowCount, Long fileSizeBytes, Integer partCount, String errorMessage, Instant createdAt, Instant expiresAt, boolean downloadable)`
  - `ExportJobPersistenceService`:
    - `ExportJobEntity createPending(UUID userId, String sessionId, String toolCallId, ExportSourceType sourceType, UUID environmentId, UUID buildId, ExportFetchMode fetchMode, String queryPayloadJson, String fileName, String formatScript)`
    - `Optional<ExportJobEntity> findOwned(UUID jobId, UUID userId)`
    - `Optional<ExportJobEntity> claimNextActive(String leaseOwner, Duration leaseDuration)`
    - `void markExportingData(UUID jobId, String rawPrefix)`
    - `void markFormatting(UUID jobId, long exportedRowCount, String formatScriptKey, String k8sJobName)`
    - `void markSucceeded(UUID jobId, String fileName, String outputObjectKey, long rowCount, long fileSizeBytes, int partCount, Instant expiresAt)`
    - `void markFailed(UUID jobId, String errorMessage)`
    - `List<ExportJobEntity> findExpiredSucceeded(Instant now, int batchLimit)`
    - `void markExpired(UUID jobId)`

- [ ] **Step 1: Write the failing test in `ExportJobPersistenceServiceTest.java`**
  Write tests covering:
  - `createPendingAndFindOwnedEnforcesUserOwnership`: creates a `PENDING` job for `userA`, verifies `findOwned(jobId, userA)` returns it and `findOwned(jobId, userB)` returns `Optional.empty()`.
  - `claimNextActiveSkipsLockedOrLeasedRows`: creates one `PENDING` job, `claimNextActive("pod-1", Duration.ofMinutes(2))` claims it, a second immediate `claimNextActive("pod-2", Duration.ofMinutes(2))` returns `Optional.empty()`, and after lease expiry `pod-2` can claim it.
  - `stateTransitionsAndExpiration`: transitions `PENDING -> EXPORTING_DATA -> FORMATTING -> SUCCEEDED`, verifies `findExpiredSucceeded` returns jobs with `expires_at <= now`, and `markExpired` transitions status to `EXPIRED`.

- [ ] **Step 2: Run test to verify it fails**
  Run: `./mvnw -pl backend/persistence test -Dtest=ExportJobPersistenceServiceTest`
  Expected: FAIL (missing classes / migration).

- [ ] **Step 3: Create model types, Flyway `V27__excel_export_job.sql`, entity, mapper, and persistence service**
  - `V27__excel_export_job.sql`: create `export_jobs` table with `id UUID PRIMARY KEY`, `user_id UUID NOT NULL`, `session_id VARCHAR(100) NOT NULL`, `tool_call_id VARCHAR(128)`, `status VARCHAR(32) NOT NULL`, `source_type VARCHAR(16) NOT NULL`, `environment_id UUID NOT NULL`, `build_id UUID NOT NULL`, `fetch_mode VARCHAR(16) NOT NULL`, `query_payload_json JSONB NOT NULL`, `format_script TEXT NOT NULL`, `file_name VARCHAR(255) NOT NULL`, `raw_prefix VARCHAR(512)`, `format_script_key VARCHAR(512)`, `k8s_job_name VARCHAR(128)`, `output_object_key VARCHAR(512)`, `exported_row_count BIGINT`, `row_count BIGINT`, `file_size_bytes BIGINT`, `part_count INTEGER`, `error_message TEXT`, `lease_owner VARCHAR(128)`, `lease_until TIMESTAMPTZ`, `expires_at TIMESTAMPTZ`, plus standard `BaseEntity` audit columns (`created_at`, `updated_at`, `is_deleted`, `deleted_at`) and indexes on `(user_id, session_id)` and `(status, lease_until)`.
  - `ExportJobMapper`: custom SQL method for atomic lease claim using `SELECT ... FROM export_jobs WHERE status IN ('PENDING','EXPORTING_DATA','FORMATTING') AND is_deleted = false AND (lease_until IS NULL OR lease_until < NOW()) ORDER BY created_at ASC FOR UPDATE SKIP LOCKED LIMIT 1` inside a `@Transactional` claim in `ExportJobPersistenceService`.

- [ ] **Step 4: Run tests to verify pass**
  Run: `./mvnw -pl backend/model,backend/persistence test -Dtest=ExportJobPersistenceServiceTest`
  Expected: PASS.

- [ ] **Step 5: Commit**
  ```bash
  git add backend/model backend/persistence
  git commit -m "feat(export): add export job models, V27 migration, and lease-based persistence"
  ```

---

### Task 2: S3 Object Storage Abstraction & Streaming CSV Part Writer

**Files:**
- Modify: `backend/app/pom.xml` (add `software.amazon.awssdk:s3`)
- Create: `backend/tool/src/main/java/com/dataagent/tool/export/ExportObjectStore.java`
- Create: `backend/tool/src/main/java/com/dataagent/tool/export/StreamingCsvPartWriter.java`
- Create: `backend/app/src/main/java/com/dataagent/app/export/ExportStorageProperties.java`
- Create: `backend/app/src/main/java/com/dataagent/app/export/S3ExportObjectStore.java`
- Test: `backend/tool/src/test/java/com/dataagent/tool/export/StreamingCsvPartWriterTest.java`
- Test: `backend/app/src/test/java/com/dataagent/app/export/S3ExportObjectStoreTest.java`

**Interfaces:**
- Consumes: none from prior tasks
- Produces:
  - `ExportObjectStore`:
    - `void putBytes(String objectKey, byte[] content, String contentType)`
    - `void putStream(String objectKey, InputStream stream, long contentLength, String contentType)`
    - `OutputStream openStreamingUpload(String objectKey, String contentType)` (or multipart part uploader)
    - `InputStream getStream(String objectKey)`
    - `byte[] getBytes(String objectKey)`
    - `Optional<URI> presignDownload(String objectKey, String downloadFileName, Duration ttl)`
    - `void deletePrefix(String prefix)`
  - `StreamingCsvPartWriter implements AutoCloseable`:
    - `StreamingCsvPartWriter(ExportObjectStore objectStore, String rawPrefix, List<String> columnNames, long maxPartBytes)`
    - `void writeRow(List<String> values) throws IOException`
    - `long totalRowCount()`
    - `List<String> writtenPartKeys()`

- [ ] **Step 1: Write failing tests in `StreamingCsvPartWriterTest.java` and `S3ExportObjectStoreTest.java`**
  - `StreamingCsvPartWriterTest`:
    - `escapesCommasQuotesAndNewlinesAndPreservesLongNumericIds`: writes values including `"a,b"`, `"quote\"val"`, `"line1\nline2"`, `"12345678901234567890"` and asserts RFC 4180 CSV output.
    - `splitsIntoMultiplePartFilesWhenMaxPartBytesExceeded`: sets `maxPartBytes = 128`, writes 20 rows, asserts `writtenPartKeys()` contains `part-0001.csv`, `part-0002.csv`, ..., each starting with the CSV header row, and `totalRowCount() == 20`.
  - `S3ExportObjectStoreTest`: verifies `putBytes`, `getStream`, `deletePrefix`, and path-style endpoint config for MinIO using a stubbed `S3Client`.

- [ ] **Step 2: Run tests to verify failure**
  Run: `./mvnw -pl backend/tool,backend/app test -Dtest=StreamingCsvPartWriterTest,S3ExportObjectStoreTest`
  Expected: FAIL.

- [ ] **Step 3: Implement `ExportObjectStore`, `StreamingCsvPartWriter`, `ExportStorageProperties`, and `S3ExportObjectStore`**
  - `ExportStorageProperties` (`@ConfigurationProperties("app.export.storage")`): `endpoint`, `region`, `bucket`, `accessKey`, `secretKey`, `pathStyleAccess` (default `true` for MinIO compatibility), `presignedDownloadEnabled` (default `false`), `presignedTtlSeconds` (default `300`), `retentionDays` (default `7`).
  - `StreamingCsvPartWriter`: writes UTF-8 CSV rows into a bounded temp file or buffered chunk per part, flushes each completed part (`raw/{jobId}/part-0001.csv`) to `ExportObjectStore` and deletes temp buffer immediately on part roll/close.

- [ ] **Step 4: Run tests to verify pass**
  Run: `./mvnw -pl backend/tool,backend/app test -Dtest=StreamingCsvPartWriterTest,S3ExportObjectStoreTest`
  Expected: PASS.

- [ ] **Step 5: Commit**
  ```bash
  git add backend/tool backend/app
  git commit -m "feat(export): add S3 ExportObjectStore and streaming CSV part writer"
  ```

---

### Task 3: Shared `DeployedQueryClient`, `mode=FULL_QUERY` (`limit <= 100000`), and `MetricPlatformStreamingDataExporter`

**Files:**
- Create: `backend/tool/src/main/java/com/dataagent/tool/metric/DeployedQueryClient.java`
- Create: `backend/tool/src/main/java/com/dataagent/tool/export/DataExporter.java`
- Create: `backend/tool/src/main/java/com/dataagent/tool/export/MetricPlatformStreamingDataExporter.java`
- Modify: `backend/tool/src/main/java/com/dataagent/tool/metric/AbstractDeployedQueryTool.java`
- Modify: `backend/tool/src/main/java/com/dataagent/tool/metric/QuerySqlTool.java`
- Modify: `backend/tool/src/main/java/com/dataagent/tool/metric/QueryMetricsTool.java`
- Modify: `backend/tool/src/main/resources/metric-platform/query-sql.schema.json`
- Modify: `backend/tool/src/main/resources/metric-platform/query-metrics.schema.json`
- Test: `backend/tool/src/test/java/com/dataagent/tool/metric/QueryToolModeContractTest.java`
- Test: `backend/tool/src/test/java/com/dataagent/tool/export/MetricPlatformStreamingDataExporterTest.java`

**Interfaces:**
- Consumes: `ExportObjectStore`, `StreamingCsvPartWriter`, `ExportFetchMode`, `ExportSourceType`
- Produces:
  - `DeployedQueryClient`:
    - `JsonNode resolveDeployedAsset(UUID environmentId, UUID expectedBuildId, String kind, Predicate<JsonNode> matchesTarget, String platformToken)`
    - `ObjectNode executeJson(JsonNode deployedAsset, String endpoint, ObjectNode body, String platformToken)`
    - `void streamQueryRows(UUID buildId, String endpoint, ObjectNode body, String platformToken, Duration readTimeout, RowStreamConsumer consumer)`
  - `DataExporter`:
    - `ExportDataResult exportToStorage(ExportDataRequest request)` where `ExportDataResult` is `record(long exportedRowCount, List<String> partKeys, String schemaKey)`
  - Updated `query_sql` schema: `mode` enum `["PREVIEW", "FULL_QUERY"]` (default `"PREVIEW"`), `limit` maximum `100000` (applies to `PREVIEW`, ignored/omitted in `FULL_QUERY`).
  - Updated `query_metrics` schema: `mode` enum `["QUERY", "EXPLAIN", "FULL_QUERY"]` (default `"QUERY"`), `limit` maximum `100000` (applies to `QUERY`).

- [ ] **Step 1: Write failing tests**
  - `QueryToolModeContractTest`:
    - Verifies `query-sql.schema.json` accepts `mode: "PREVIEW"` with `limit: 100000`, rejects `limit: 100001` in `PREVIEW`, and accepts `mode: "FULL_QUERY"` without `limit`.
    - Verifies `query-metrics.schema.json` includes `"FULL_QUERY"` in `mode` enum.
    - Verifies `QuerySqlTool` in `FULL_QUERY` mode directs callers to use `export_excel` (or delegates cleanly without dumping raw rows into LLM context).
  - `MetricPlatformStreamingDataExporterTest` (using `com.sun.net.httpserver.HttpServer`):
    - `streamsSingleFullQueryDirectlyToCsvPartsAndSchemaJson`: serves a streaming JSON response with 5,000 rows without `limit`, asserts `BodyHandlers.ofInputStream()` + Jackson `JsonParser` streams all 5,000 rows to `ExportObjectStore` (`part-0001.csv` + `schema.json`) and returns `exportedRowCount == 5000`.
    - `supportsKeysetAndPartitionFallbackModes`: verifies `KEYSET` appends `WHERE cursor > last ORDER BY cursor ASC LIMIT batchSize` across 3 pages and `PARTITION` substitutes `:slice` across 2 partition values.

- [ ] **Step 2: Run tests to verify failure**
  Run: `./mvnw -pl backend/tool test -Dtest=QueryToolModeContractTest,MetricPlatformStreamingDataExporterTest,ToolSchemaContractTest`
  Expected: FAIL.

- [ ] **Step 3: Refactor `DeployedQueryClient`, update `QuerySqlTool` / `QueryMetricsTool` & schemas, implement `MetricPlatformStreamingDataExporter`**
  - Keep existing `AbstractDeployedQueryTool` behavior intact for `PREVIEW` / `QUERY` / `EXPLAIN` while raising `limit` max to `100000`.
  - In `DeployedQueryClient.streamQueryRows(...)`: use `HttpResponse.BodyHandlers.ofInputStream()` and `tools.jackson.core.JsonParser` to iterate column metadata and row arrays without building an in-memory `JsonNode` tree.
  - Write `raw/{jobId}/schema.json` containing column names and types for the Python sandbox.

- [ ] **Step 4: Run all `backend/tool` tests**
  Run: `./mvnw -pl backend/tool test`
  Expected: PASS (including existing `ToolSchemaContractTest`).

- [ ] **Step 5: Commit**
  ```bash
  git add backend/tool
  git commit -m "feat(export): add FULL_QUERY mode (100k preview limit) and streaming DataExporter"
  ```

---

### Task 4: Python Sandbox Image, `agent_excel_sdk`, and `entrypoint.sh`

**Files:**
- Create: `sandbox/excel-formatter/Dockerfile`
- Create: `sandbox/excel-formatter/entrypoint.sh`
- Create: `sandbox/excel-formatter/storage_helper.py`
- Create: `sandbox/excel-formatter/agent_excel_sdk/__init__.py`
- Create: `sandbox/excel-formatter/agent_excel_sdk/themes.py`
- Create: `sandbox/excel-formatter/agent_excel_sdk/pipeline.py`
- Test: `sandbox/excel-formatter/tests/test_pipeline.py`
- Test: `sandbox/excel-formatter/tests/test_entrypoint.py`

**Interfaces:**
- Consumes: `/work/input/part-*.csv`, `/work/input/schema.json`, `/work/script/format.py`
- Produces:
  - Container image `data-agent/excel-sandbox:latest` (non-root UID `10001`, read-only rootfs compatible, Python 3.12 + `xlsxwriter` + `boto3` for `storage_helper.py`)
  - `agent_excel_sdk` public API:
    - `ExportPipeline(input_dir, output_dir, output_name, theme="business_blue", max_rows_per_file=1_000_000)`
    - `TitleBlock(title, subtitle=None, meta_lines=None)`
    - `ColumnStyle(title=None, width=None, num_format=None, align=None, hidden=False)`
    - `ConditionalRule(column, rule_type, criteria=None, value=None, style=None)` (supports `negative_red`, `threshold_highlight`, `data_bar`, `color_scale`)
    - `ChartSpec(chart_type, title, categories_col, values_cols, position)` (for summary sheets)
    - `pipeline.configure(title_block=None, freeze_panes=(1, 0), auto_filter=True, columns=None, conditional_rules=None, summary_sheet=None)`
    - `pipeline.run()` -> writes `/work/output/<output_name>` (`.xlsx` or `.zip`) and `/work/output/manifest.json` (`artifactFileName`, `isZip`, `partCount`, `rowCount`, `fileSizeBytes`)
  - `entrypoint.sh`: runs `python /work/script/format.py`; on `trap EXIT` atomically writes `/work/output/_STATUS` (`OK` or `FAILED:<code>`).
  - `storage_helper.py`: `fetch` mode (InitContainer: downloads `raw/{jobId}/*` and `scripts/{jobId}/format.py`) and `upload` mode (Uploader: polls `/work/output/_STATUS`; on `OK` uploads `/work/output/*` excluding `_STATUS` to `output/{jobId}/`; on `FAILED` exits `0` immediately).

- [ ] **Step 1: Write failing `pytest` tests in `test_pipeline.py` and `test_entrypoint.py`**
  - `test_single_xlsx_with_theme_title_cjk_widths_and_conditional_format`: builds a CSV with CJK headers, long 20-digit order IDs, negative and positive numbers; runs `ExportPipeline(theme="business_blue", ...)` with `TitleBlock` and `ConditionalRule`; asserts `.xlsx` is readable, `manifest.json` has exact `rowCount`, `isZip=False`, long numeric ID is stored as text (`@`), and estimated column widths accommodate CJK text.
  - `test_auto_splits_into_zip_above_max_rows_per_file`: sets `max_rows_per_file=50`, feeds 125 rows across 2 CSV parts, asserts output is `.zip` containing 3 `.xlsx` files (`partCount == 3`), `manifest.json` has `isZip=True`, `rowCount == 125`, and `artifactFileName.endswith(".zip")`.
  - `test_entrypoint_writes_failed_status_on_crash`: runs `entrypoint.sh` against a script that raises `RuntimeError("boom")`, asserts non-zero exit code and `/work/output/_STATUS` starts with `FAILED:`.
  - `test_storage_helper_uploader_exits_immediately_on_failed_status`: writes `FAILED:1` to `_STATUS`, runs `storage_helper.py upload`, asserts it exits `0` immediately without attempting S3 upload.

- [ ] **Step 2: Run `pytest` to verify failure**
  Run: `pytest sandbox/excel-formatter/tests -v`
  Expected: FAIL.

- [ ] **Step 3: Implement `themes.py`, `pipeline.py`, `entrypoint.sh`, `storage_helper.py`, and `Dockerfile`**
  - Pre-scan first 1,000 rows for CJK-weighted column width estimation (`len_cjk`: CJK char width 2.0, ASCII 1.1, clamped `[10, 60]`) before opening `xlsxwriter.Workbook(..., {'constant_memory': True})`.
  - Provide built-in themes: `business_blue`, `minimal_slate`, `finance`.
  - Ensure `Dockerfile` creates user `10001`, installs `agent_excel_sdk` read-only in site-packages, and sets `USER 10001`.

- [ ] **Step 4: Run `pytest` to verify pass**
  Run: `pytest sandbox/excel-formatter/tests -v`
  Expected: PASS.

- [ ] **Step 5: Commit**
  ```bash
  git add sandbox/excel-formatter
  git commit -m "feat(sandbox): add Python streaming Excel SDK, themes, entrypoint, and Dockerfile"
  ```

---

### Task 5: `KubernetesJobSandboxRunner` (K8s `Job` Orchestration)

**Files:**
- Modify: `backend/app/pom.xml` (add `io.fabric8:kubernetes-client` and `io.fabric8:kubernetes-server-mock` test scope)
- Create: `backend/app/src/main/java/com/dataagent/app/export/SandboxK8sProperties.java`
- Create: `backend/app/src/main/java/com/dataagent/app/export/SandboxJobRunner.java`
- Create: `backend/app/src/main/java/com/dataagent/app/export/KubernetesJobSandboxRunner.java`
- Test: `backend/app/src/test/java/com/dataagent/app/export/KubernetesJobSandboxRunnerTest.java`

**Interfaces:**
- Consumes: `ExportStorageProperties`
- Produces:
  - `SandboxJobRunner`:
    - `String submitFormatJob(UUID jobId, String rawPrefix, String scriptObjectKey, String outputPrefix)` (returns `k8sJobName`)
    - `SandboxJobState inspectJob(String k8sJobName)` where `SandboxJobState` is `record(Status status, String failureLog)` (`RUNNING`, `SUCCEEDED`, `FAILED`)

- [ ] **Step 1: Write failing tests in `KubernetesJobSandboxRunnerTest.java`**
  - `submittedJobEnforcesSecurityIsolationAndMinimalConfig`: submits a job against Fabric8 mock server, inspects created `batch/v1` `Job`, and asserts:
    - Namespace is `agent-sandbox`, `backoffLimit == 0`, `activeDeadlineSeconds == 1800`, `ttlSecondsAfterFinished == 600`.
    - `automountServiceAccountToken` is `false`.
    - `MainContainer` has `runAsNonRoot=true`, `readOnlyRootFilesystem=true`, `allowPrivilegeEscalation=false`, drops `ALL` capabilities, mounts `/work/input` (readOnly), `/work/script` (readOnly), `/work/output` (readWrite), and has **zero** `envFrom` / `secretKeyRef` credentials.
    - `InitContainer` and `Uploader` mount the static secret `sandbox-s3-credentials`.
  - `inspectJobReportsSucceededAndReadsTailLogsOnFailure`: mocks `Job` status transitions and Pod logs (`pods/log`), asserts `SUCCEEDED` and `FAILED` with truncated tail log.

- [ ] **Step 2: Run test to verify failure**
  Run: `./mvnw -pl backend/app test -Dtest=KubernetesJobSandboxRunnerTest`
  Expected: FAIL.

- [ ] **Step 3: Implement `SandboxK8sProperties`, `SandboxJobRunner`, and `KubernetesJobSandboxRunner`**
  - Support both in-cluster config (production K8s) and `kubeconfig` path (`app.sandbox.k8s.kubeconfig`) for local K8s (OrbStack / Docker Desktop K8s / `kind`).
  - Support optional `runtimeClassName` (`app.sandbox.k8s.runtime-class`, null/blank in local K8s) and `nodeSelector` map.

- [ ] **Step 4: Run test to verify pass**
  Run: `./mvnw -pl backend/app test -Dtest=KubernetesJobSandboxRunnerTest`
  Expected: PASS.

- [ ] **Step 5: Commit**
  ```bash
  git add backend/app
  git commit -m "feat(export): add KubernetesJobSandboxRunner with Pod security baseline"
  ```

---

### Task 6: `ExportExcelTool`, `ExportJobOrchestrator`, and Expiration Cleaner

**Files:**
- Create: `backend/tool/src/main/resources/metric-platform/export-excel.schema.json`
- Create: `backend/tool/src/main/java/com/dataagent/tool/export/ExportJobCreator.java`
- Create: `backend/tool/src/main/java/com/dataagent/tool/export/ExportExcelTool.java`
- Create: `backend/app/src/main/java/com/dataagent/app/export/ExportJobOrchestrator.java`
- Create: `backend/app/src/main/java/com/dataagent/app/export/ExportExpirationCleaner.java`
- Create: `backend/app/src/main/java/com/dataagent/app/config/ExportConfiguration.java`
- Modify: `backend/app/src/main/java/com/dataagent/app/config/ChatConfiguration.java` (update system prompt with `export_excel` & `FULL_QUERY` guidance)
- Test: `backend/tool/src/test/java/com/dataagent/tool/export/ExportExcelToolTest.java`
- Test: `backend/app/src/test/java/com/dataagent/app/export/ExportJobOrchestratorTest.java`

**Interfaces:**
- Consumes: `ExportJobPersistenceService`, `ExportObjectStore`, `DataExporter`, `SandboxJobRunner`, `DeployedQueryClient`, `AccountService.platformToken(UUID)`
- Produces:
  - `ExportExcelTool` (`ToolCallback`, registered name `export_excel`)
  - `ExportJobOrchestrator` (`@Scheduled` multi-replica lease worker advancing `PENDING -> EXPORTING_DATA -> FORMATTING -> SUCCEEDED/FAILED`)
  - `ExportExpirationCleaner` (`@Scheduled` job deleting expired S3 prefixes and marking `EXPIRED`)

- [ ] **Step 1: Write failing tests**
  - `ExportExcelToolTest`: verifies `ExportExcelTool` reads `userId` & `sessionId` from `ToolContext`, validates `environmentId` + `expectedBuildId` synchronously, persists a `PENDING` job via `ExportJobCreator`, and returns JSON `{ jobId, status: "PENDING", fileName, message }`.
  - `ExportJobOrchestratorTest`:
    - `happyPathAdvancesPendingToSucceeded`: runs orchestrator ticks through `PENDING -> EXPORTING_DATA -> FORMATTING -> SUCCEEDED`, asserts `manifest.json` is parsed and `export_jobs` is updated with `outputObjectKey`, `rowCount`, `fileSizeBytes`, `partCount`, and 7-day `expiresAt`.
    - `rejectsPathTraversalInManifestArtifactFileName`: puts `manifest.json` with `artifactFileName: "../../other/secret.xlsx"`, asserts job is marked `FAILED` and not `SUCCEEDED`.
    - `rejectsRowCountMismatchBetweenExportedAndManifest`: `exportedRowCount = 5000` while `manifest.rowCount = 4999`, asserts job is marked `FAILED` with clear mismatch error.
    - `expirationCleanerDeletesS3PrefixesAndMarksExpired`: verifies `raw/{id}/`, `scripts/{id}/`, `output/{id}/` are deleted and status becomes `EXPIRED`.

- [ ] **Step 2: Run tests to verify failure**
  Run: `./mvnw -pl backend/tool,backend/app test -Dtest=ExportExcelToolTest,ExportJobOrchestratorTest`
  Expected: FAIL.

- [ ] **Step 3: Implement `ExportExcelTool`, `ExportJobOrchestrator`, `ExportExpirationCleaner`, `ExportConfiguration`, and system prompt update**
  - Validate `artifactFileName` against `^[\\p{L}\\p{N}._ -]{1,200}$` (no `/`, `\`, or `..`).
  - Gate `ExportConfiguration` with `@ConditionalOnProperty(prefix = "app.export", name = "enabled", havingValue = "true")` so existing tests without K8s/S3 stay green by default.

- [ ] **Step 4: Run tests to verify pass**
  Run: `./mvnw -pl backend/tool,backend/app test -Dtest=ExportExcelToolTest,ExportJobOrchestratorTest,ToolSchemaContractTest`
  Expected: PASS.

- [ ] **Step 5: Commit**
  ```bash
  git add backend/tool backend/app
  git commit -m "feat(export): add export_excel tool, async orchestrator, and expiration cleaner"
  ```

---

### Task 7: `ExportController` (Status Polling & Authenticated Download API)

**Files:**
- Create: `backend/app/src/main/java/com/dataagent/app/api/ExportController.java`
- Test: `backend/app/src/test/java/com/dataagent/app/api/ExportControllerTest.java`

**Interfaces:**
- Consumes: `ExportJobPersistenceService`, `ExportObjectStore`, `ExportStorageProperties`, `AccountPrincipal`, `ExportJobView`
- Produces:
  - `GET /api/exports/{jobId}` -> `200 OK` `ExportJobView` (or `404` if not found / not owned)
  - `GET /api/exports/{jobId}/download` -> `200 OK` `StreamingResponseBody` with `Content-Disposition: attachment; filename="..."; filename*=UTF-8''...` (or `302 Found` when presigned download enabled; `404` if not owned; `409` if not yet `SUCCEEDED`; `410` if `EXPIRED`)

- [ ] **Step 1: Write failing tests in `ExportControllerTest.java`**
  - `getStatusReturnsOwnedJobAndReturns404ForOtherUser`
  - `downloadStreamsBytesWithUtf8Rfc5987ContentDispositionForChineseFileName` (filename `2026Q4_销售明细.xlsx`)
  - `downloadReturns410WhenExpiredAnd404ForOtherUser`

- [ ] **Step 2: Run test to verify failure**
  Run: `./mvnw -pl backend/app test -Dtest=ExportControllerTest`
  Expected: FAIL.

- [ ] **Step 3: Implement `ExportController.java`**
  - Use `ContentDisposition.attachment().filename(fileName, StandardCharsets.UTF_8).build()` so CJK filenames work cleanly across browsers.
  - Stream directly from `ExportObjectStore.getStream(job.getOutputObjectKey())` into `StreamingResponseBody` (never buffer file bytes into JVM memory).

- [ ] **Step 4: Run test to verify pass**
  Run: `./mvnw -pl backend/app test -Dtest=ExportControllerTest`
  Expected: PASS.

- [ ] **Step 5: Commit**
  ```bash
  git add backend/app
  git commit -m "feat(export): add authenticated ExportController status and streaming download endpoints"
  ```

---

### Task 8: Frontend Export Task Card & Local K8s Scaffold (`deploy/local-k8s/`)

**Files:**
- Modify: `frontend/src/types.ts` (add `ExportJobView` type)
- Modify: `frontend/src/api.ts` (add `fetchExportJob(jobId)` and `exportDownloadUrl(jobId)`)
- Create: `frontend/src/ExportTaskCard.tsx`
- Modify: `frontend/src/App.tsx` (render `ExportTaskCard` when `tool.name === 'export_excel'` and result contains `jobId`)
- Create: `deploy/local-k8s/docker-compose.minio.yml`
- Create: `deploy/local-k8s/namespace-and-rbac.yaml`
- Create: `deploy/local-k8s/network-policy.yaml`
- Create: `deploy/local-k8s/README.md`

**Interfaces:**
- Consumes: `GET /api/exports/{jobId}`, `GET /api/exports/{jobId}/download`, `AgentToolCall` (`frontend/src/types.ts`)
- Produces:
  - `ExportTaskCard` React component (polls every 3s while status is `PENDING | EXPORTING_DATA | FORMATTING`, stops on `SUCCEEDED | FAILED | EXPIRED`, shows stage label, row count, human-readable file size, `.zip` part count badge, error message, and download link)
  - Local K8s manifests for `agent-sandbox` namespace, static MinIO Secret, minimal RBAC (no `secrets`, no `pods/exec`), and `NetworkPolicy`

- [ ] **Step 1: Add `ExportJobView` to `frontend/src/types.ts` and `fetchExportJob` / `exportDownloadUrl` to `frontend/src/api.ts`**
  Match backend `ExportJobView` JSON fields verbatim.

- [ ] **Step 2: Implement `frontend/src/ExportTaskCard.tsx` and wire into `frontend/src/App.tsx`**
  Parse `jobId` from `tool.result` JSON when `tool.name === 'export_excel'`; clean up polling interval on unmount or terminal state; restore state seamlessly when opening historical conversations.

- [ ] **Step 3: Create `deploy/local-k8s/` manifests and `README.md`**
  Include exact commands for OrbStack / Docker Desktop K8s / `kind` + MinIO bucket bootstrap + `docker build -t data-agent/excel-sandbox:latest sandbox/excel-formatter` + Spring Boot local profile properties.

- [ ] **Step 4: Verify frontend build and full backend test suite**
  Run: `cd frontend && npm run build`
  Expected: TypeScript compilation and Vite production bundle succeed with 0 errors.
  Run: `./mvnw test`
  Expected: All backend unit and contract tests PASS.

- [ ] **Step 5: Commit**
  ```bash
  git add frontend deploy/local-k8s
  git commit -m "feat(export): add frontend ExportTaskCard and local K8s + MinIO dev scaffold"
  ```
