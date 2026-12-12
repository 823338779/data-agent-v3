# 一次性 Python 沙箱与 MinIO 文件下载 Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Agent 一次调用 `run_python` 就能执行脚本、获得输出并下载生成的文件，随后销毁执行环境。

**Architecture:** 先打通独立的 Python 镜像、Kubernetes Job 和 MinIO，再接入对话工具与下载入口。工具在调用线程等待两个容器退出，后端根据登录身份列出已上传的文件。用真实集群验证通过后，按代码职责移除 Excel 专属链路。

**Tech Stack:** Java 17、Spring Boot 4.2、Spring AI 2.1、Fabric8 7.1、AWS SDK v2、Python 3.12、boto3、Kubernetes、MinIO、React、Vitest。

**Spec:** [一次性 Python 沙箱与文件下载](../specs/2026-12-12-one-shot-python-sandbox-design.md)

> **实施记录**　集群测试复现了脚本提前写入完成标记导致漏传的问题。任务 1 至 3 的共享信号设计已由 Python 初始化容器和后续上传容器取代。任务 4 和 6 的特殊文件名采用带 `~` 前缀的 Base64URL 路径段，避免默认 HTTP 防火墙拒绝下载。以更新后的设计文档为准。

## Global Constraints

- 用户确定一次性沙箱、Tool 内同步完成、保留 MinIO、先用最小业务验证。仅接收脚本，首版不传入业务查询数据或用户文件，不复用工作区。
- 设计草案建议值作为本计划的验收基线。代码最多 64 KiB UTF-8，stdout 和 stderr 各最多 8 KiB，截断须可见。允许 0 至 10 个文件，单个最多 10 MiB，合计最多 20 MiB，保留 7 天。
- 无导出线程池、数据库任务租约、新任务表或进度轮询 API。保留现有对话 SSE、普通 SQL 预览、指标查询、登录及工作流。
- 仅限受控环境。主容器无 MinIO、平台和集群凭据。Pod 不挂载服务账号令牌，出口只允许必要的 DNS 和 MinIO。脚本输出、文件名和日志都按不可信输入处理。
- 遵循 AGENTS.md。Java 不用 var 或内部类型，测试同样遵守。纯数据类型放 model，对应职责放各模块。无新平台依赖。
- 从当前分支增量改造。589cfff、36d3d8a 仅涉及模块拆分等部分调整，通过逐项删除旧实现保留后续重构。保留 V27 和历史数据，忽略已搁置的同步 Excel 草稿及无关 RAG 变更。

## Review Focus

1. stdout 和 stderr 同时超长且中文恰好跨越字节边界时，不死锁、无乱码、各自限长。任务 1。
2. 输出目录含正常文件和非法项，或文件在检查后被替换时，不跟随链接，不发布部分结果。任务 2、5。
3. Python 容器被强制终止，上传容器仍在等待时，工具及时报错并回收资源。任务 3。
4. 同名文件由不同用户生成，或 URL 携带编码路径分隔符时，不跨用户读取。任务 4。
5. 回放历史工具结果时，过期文件给出明确提示，外站或伪造的链接不可点击。任务 6。

---

## 文件地图与执行约定

仓库根目录执行下列命令。下文用缩写标明源码根目录，测试路径将 `src/main/java` 替换为 `src/test/java`，如 AT 表示 A 的测试目录。

| 缩写 | 路径 | 责任 |
|---|---|---|
| M | `backend/model/src/main/java/com/dataagent/model` | sandbox 下的输入输出与配置 |
| S | `backend/sandbox/src/main/java/com/dataagent/sandbox` | Job、脚本、容器状态与回收 |
| T | `backend/tool/src/main/java/com/dataagent/tool` | ToolCallback 和同步执行接口 |
| A | `backend/app/src/main/java/com/dataagent/app` | 组合执行与存储、装配、鉴权下载 |
| P | `backend/persistence/src/main/java/com/dataagent/persistence` | 仅清理旧导出层 |
| R | `sandbox/python-runner` | 新建独立的双容器共用镜像 |
| D | `deploy/local-k8s` | 部署策略、MinIO 和验证说明 |
| F | `frontend/src` | 现有聊天工具回执的文件列表 |

每项先写测试，按该项命令确认因目标行为缺失而失败，完成后重跑同一命令。Java 命令使用以下 PowerShell 函数，编译期缺少目标类型也算首次失败。每项提交只暂存该项列出的文件，执行 `git diff --cached --check`，检查清单后按路径提交，不使用 `git add .`。

```powershell
function Test-SandboxModule([string]$module, [string]$tests) {
    mvn -pl "backend/$module" -am "-Dtest=$tests" '-Dsurefire.failIfNoSpecifiedTests=false' test
}
```

### Task 1 — 能独立运行 Python 脚本的镜像

**Files** 新建 R 下 `Dockerfile`、`runner.py`、`tests/test_runner.py`。参考 `sandbox/excel-formatter/Dockerfile` 的非 root 配置。

**Interfaces** `runner.py` 的 `main() -> int` 使用固定的 `/work/script/main.py`、`/work/output`、`/work/status/done`。容器日志只输出一条 JSON，字段为 `exitCode: int, stdout: str, stderr: str`。

- [ ] **1. 测试** 在 Linux 容器内使用 unittest 和临时目录。覆盖正常打印、退出 3、两个流各写 128 KiB 中文混合文本，以及写文件后退出。断言包括 `self.assertEqual(3, result["exitCode"])`、`self.assertLessEqual(len(text.encode("utf-8")), 8192)`、`self.assertTrue(text.endswith("[已截断]"))`、`self.assertNotIn("\ufffd", text)`。设置子进程超时使死锁可观测。
- [ ] **2. 红灯** 运行 `docker run --rm -v "${PWD}/sandbox/python-runner:/src:ro" -w /src python:3.12-slim python -m unittest discover -s tests -p test_runner.py`，确认缺少入口。
- [ ] **3. 实现** 使用 Python 3.12 标准库启动独立解释器执行只读脚本，无 shell 拼接。并行排空双管道，按字节保留前缀并为截断提示留空间。信号目录独立于文件目录，临时文件原子改名，内容为 OK 或 FAILED。按子进程退出码结束，异常信号按非零处理。镜像使用普通用户、只读程序目录，不预装 Excel SDK。
- [ ] **4. 绿灯** 重跑第 2 步，确认测试通过，日志 JSON 可解析，退出码与结束信号一致。
- [ ] **5. 提交** `feat(sandbox): run Python once with bounded stdout and stderr`。

### Task 2 — 上传生成的文件

**Files** 新建 `R/uploader.py`、`R/tests/test_uploader.py`，修改 `R/Dockerfile`。

**Interfaces** `upload(client, bucket: str, prefix: str, directory: Path) -> None` 消费任务 1 的成功信号后调用。启动入口 `python3 /opt/sandbox/uploader.py` 使用原有 S3_ENDPOINT、S3_REGION、S3_BUCKET、S3_PATH_STYLE、S3_ACCESS_KEY、S3_SECRET_KEY 和 S3_OUTPUT_PREFIX。

- [ ] **1. 测试** 用临时目录和 unittest.mock 验证零文件、中文名、10 个文件、2 × 10 MiB 恰好成功。11 个、单个 10 MiB + 1、合计 20 MiB + 1、子目录、链接、管道文件、失败信号都应满足 `client.upload_fileobj.assert_not_called()`。替换原路径后验证上传读取已验证的描述符。模拟第二个文件传输失败，断言上传进程非零退出且日志不含测试密钥。
- [ ] **2. 红灯** 复用任务 1 命令，将匹配项换成 `test_uploader.py`。测试注入假客户端，不访问真实服务。
- [ ] **3. 实现** 复用旧 storage_helper.py 中 boto3 客户端配置，延迟导入 boto3。按单层文件名预检全目录，拒绝空名、点路径、斜杠、反斜杠、控制字符及非常规文件。用不跟随链接、非阻塞的方式打开文件并用 fstat 验证，持有同一批描述符至传输结束。超限返回固定原因码。非成功信号不上传，上传异常仅输出安全的阶段或原因码。只上传至后端给定前缀。
- [ ] **4. 绿灯** 重跑测试，执行 `docker build -t data-agent/python-sandbox:local sandbox/python-runner`。镜像含两个入口和 boto3，无 Excel 依赖。
- [ ] **5. 提交** `feat(sandbox): upload bounded output files to MinIO`。

### Task 3 — 同步等待并回收一次性 Kubernetes Job

**Files** 新建 `M/sandbox/PythonOutput.java`、`M/sandbox/SandboxStorageProperties.java`、`S/PythonJobRunner.java`、`S/KubernetesPythonJobRunner.java`、`ST/KubernetesPythonJobRunnerTest.java`。修改 `S/SandboxConfiguration.java`、`ST/SandboxConfigurationTest.java`、`backend/sandbox/pom.xml`、`D/namespace-and-rbac.yaml`、`D/network-policy.yaml`。

**Interfaces** `PythonOutput(int exitCode, String stdout, String stderr)`。接口 `PythonJobRunner.run(UUID runId, String code, String outputPrefix)` 返回 PythonOutput。失败抛出带安全阶段信息的 IllegalStateException。保留既有 SandboxK8sProperties，独立绑定 app.sandbox.storage。SandboxStorageProperties 复用原配置的 endpoint、region、bucket、accessKey、secretKey、pathStyleAccess 和 retentionDays，去掉签名配置。

- [ ] **1. 测试** 复用 KubernetesJobSandboxRunnerTest 的本地 HTTP 假 API。捕获 Job、ConfigMap 和清理请求。断言 `assertEquals(2, pod.getContainers().size())`、`assertFalse(pod.getAutomountServiceAccountToken())`、`assertEquals(jobUid, owner.getUid())`，仅上传容器含 Secret。模拟 RUNNING 后成功，验证日志在删除前读取。
- [ ] **2. 测试失败路径** 模拟主进程 OOM 且上传容器仍运行、镜像启动失败、上传失败、日志不可解析、ConfigMap 创建失败、超时和中断。断言 `assertThrows(IllegalStateException.class, call)`、`assertTrue(deletedJobs.contains(jobName))`，中断后检查调用线程中断标记。普通非零退出要保留可用的退出码和脚本输出。
- [ ] **3. 红灯** `Test-SandboxModule sandbox 'KubernetesPythonJobRunnerTest,SandboxConfigurationTest'`，确认新增执行器缺失。
- [ ] **4. 实现提交** 新开关 `app.sandbox.enabled=true` 才装配新执行器。过渡期保留原 export 开关在关闭新功能时的装配，两个开关不同时开启。复用 Fabric8 客户端和 kubeconfig 读取。先创建引用必需脚本卷的 Job，取服务端 UID，再创建带 ownerReference 的同次 ConfigMap，键为 main.py。给后端角色按命名空间补充 configmaps create/delete。Job 失败不重试，restartPolicy 为 Never。
- [ ] **5. 实现隔离** 设置 `app=data-agent-python-sandbox` 和执行 ID 标签。无 init 容器，主容器 UID 10001，只读脚本卷，可写独立 tmp、输出与信号子目录。上传容器 UID 10002，只读挂载后两者，有独立 tmp。延续非 root、只读根、禁止提权、drop ALL、资源上限、RuntimeClass 与 nodeSelector。两个容器共用任务 2 的镜像，显式指定 python3 /opt/sandbox/runner.py 和 python3 /opt/sandbox/uploader.py。空卷可写权限在本地实测。Pod 侧优先使用 app.sandbox.k8s.storage-endpoint，未配置时回退至后端 endpoint。网络策略选中新标签，按实际 MinIO 目的地址和端口收窄，不照搬宽网段。
- [ ] **6. 实现等待** 复用 Job 和 Pod 查询，每秒检查一次，按剩余期限限制等待及 API 调用，沿用 1800 秒上限、600 秒 TTL。解析容器退出状态及 Job 终态，主进程异常时不等待上传信号。需要时将现有 Jackson 3 依赖从 test 调至编译期。以容器退出码核对输出，丢弃上传原始日志。finally 请求级联删除 Job 和清理已创建的 ConfigMap，中断在清理后恢复。清理错误记录 runId，保留原始失败原因。
- [ ] **7. 绿灯** 重跑第 3 步，检查成功、失败、部分创建和超时路径都退出且没有遗留请求。
- [ ] **8. 提交** `feat(sandbox): execute and clean up one-shot Kubernetes jobs`。

### Task 4 — 按登录用户列出、清理和下载文件

**Files** 新建 `M/sandbox/SandboxFile.java`、`A/sandbox/SandboxFileStore.java`、`A/api/SandboxFileController.java`、`A/config/PythonSandboxConfiguration.java`。新增 `AT/sandbox/SandboxFileStoreTest.java`、`AT/sandbox/SandboxS3Stub.java`、`AT/api/SandboxFileControllerTest.java`，参考 ExportObjectStoreS3Stub 和 ExportControllerTest。

**Interfaces** `SandboxFile(String name, long sizeBytes, String downloadUrl)`。SandboxFileStore 提供 `String prefix(UUID userId, UUID runId)`、`List<SandboxFile> list(UUID userId, UUID runId)`、`void deleteRun(UUID userId, UUID runId)`、`ResponseInputStream<GetObjectResponse> open(UUID userId, UUID runId, String fileName)`。

- [ ] **1. 测试** 固定 Clock，写入两个用户和两次执行的同名文件。断言 `assertEquals("sandbox/" + userId + "/" + runId + "/", prefix)`，空列表为 []，中文、空格、加号和百分号可往返。验证 deleteRun 不删除其他前缀。对越权、缺失、新鲜、恰满 7 天的对象分别断言 `assertEquals(expectedStatus, response.getStatusCode().value())`，依次为 404、404、200、410。验证编码斜杠、反斜杠、点路径被拒绝，无对象读取。检查附件响应头、实际字节及流关闭。
- [ ] **2. 红灯** `Test-SandboxModule app 'SandboxFileStoreTest,SandboxFileControllerTest'`，确认文件接口缺失。
- [ ] **3. 实现存储** 在新开关下复用旧 S3 客户端的 endpoint、region、bucket、path style 和凭据配置。使用私有 bucket，默认 data-agent-exports。以 ListObjectsV2 的对象名和大小构建列表，按文件名排序。按 URL 路径段编码文件名。失败清理只删除精确前缀。配置独立 Clock，不要求数据库或预签名服务。
- [ ] **4. 实现下载** `SandboxFileController.download(AccountPrincipal account, UUID runId, String fileName)` 返回 `ResponseEntity<StreamingResponseBody>`。GET `/api/sandbox/runs/{runId}/files/{fileName}` 使用现有登录鉴权，按任务 2 文件名约束校验单次解码后的路径段。打开对象后根据 Last-Modified 判定过期，失效立即关闭流。附件头使用 UTF-8 文件名、application/octet-stream、nosniff 和 no-store。对 S3 返回的对象缺失映射为 404，存储故障不得伪装成空结果。
- [ ] **5. 绿灯** 重跑第 2 步，断言下载响应逐字节一致，凭据、用户 ID 和 bucket 均不出现在链接里。
- [ ] **6. 提交** `feat(sandbox): stream owner-scoped MinIO downloads`。

### Task 5 — 串联一次同步 Tool 调用

**Files** 新建 `M/sandbox/SandboxResult.java`、`T/sandbox/RunPythonTool.java`、`T/sandbox/SandboxExecutor.java`、`A/sandbox/SandboxService.java` 和 `backend/tool/src/main/resources/sandbox/run-python.schema.json`。修改 `A/config/PythonSandboxConfiguration.java`。测试为 `TT/sandbox/RunPythonToolTest.java`、`AT/sandbox/SandboxServiceTest.java`、`AT/sandbox/PythonSandboxConfigurationTest.java`。

**Interfaces** `SandboxResult(int exitCode, String stdout, String stderr, List<SandboxFile> files)`。SandboxService 实现 `SandboxExecutor.execute(UUID userId, String code)`，返回 SandboxResult。消费任务 3 的 run 和任务 4 的 prefix、list、deleteRun。

- [ ] **1. 测试工具** `RunPythonTool.call(String input, ToolContext context)` 只接受必填 code。验证 `assertEquals("run_python", tool.getToolDefinition().name())`、`assertEquals(userId, capturedUserId)`。拒绝未登录、空代码、额外输入和超过 65536 字节的多字节脚本，恰好上限通过。
- [ ] **2. 测试同步顺序** 用测试线程和 CountDownLatch 控制假 runner，进入后断言 `assertFalse(call.isDone())`，释放后断言 `assertEquals(List.of("run", "list", "return"), events)`。执行和列文件发生在调用线程。模拟已上传一个文件后失败，断言 `assertTrue(store.list(userId, runId).isEmpty())`，其他执行的文件仍在。校验工具错误回执无文件地址、无原始存储异常。开关关闭时工具、客户端和控制器均不注册。
- [ ] **3. 红灯** `Test-SandboxModule app 'RunPythonToolTest,SandboxServiceTest,PythonSandboxConfigurationTest'`，确认尚未注册新工具。
- [ ] **4. 实现** ToolCallback 从 AccountToolContext 读取 userId。Service 生成 UUID，用同一前缀调用 runner，等 Job 成功后再 list。失败先停止执行再尽力 deleteRun，清理异常不覆盖执行错误。执行失败用已脱敏的 IllegalStateException 进入 ToolBatchExecutor 的 errorResult 分支。避免使用可能被异常处理器转为成功文本的 ToolExecutionException。用真实 ToolBatchExecutor 执行失败用例，断言 `assertTrue(receipt.isError())`。成功仅序列化 SandboxResult，不返回等待状态、原始对象键、文件字节或凭据。
- [ ] **5. 装配** 声明受开关控制的 RunPythonTool Bean，复用 ChatConfiguration 中普通对话的 List<ToolCallback>。工具描述告知只能运行自带样例数据，输出路径为 /work/output，不把查询结果或令牌嵌入脚本。保持默认工作流工具集合不变。
- [ ] **6. 绿灯** 重跑第 3 步，确认工具返回时文件已可列出，第二次调用使用不同 runId。
- [ ] **7. 提交** `feat(tool): finish Python execution and file discovery in run_python`。

### Task 6 — 在聊天中显示下载结果

**Files** 新建 `F/SandboxFiles.tsx`、`F/SandboxFiles.test.tsx`，修改 `F/App.tsx`、`F/api.ts`、`F/types.ts`。

**Interfaces** `SandboxFile = { name: string; sizeBytes: number; downloadUrl: string }`，`SandboxFiles({ result }: { result: string })`，`downloadSandboxFile(file: SandboxFile): Promise<void>`。

- [ ] **1. 测试** 传入任务 5 的成功回执，断言 `expect(screen.getAllByRole('button')).toHaveLength(2)`，重新挂载后仍可下载且 `expect(fetch).not.toHaveBeenCalled()`。覆盖空文件列表、运行中、错误回执、非法 JSON、外站或协议相对 URL、异常路径和 HTML 文件名。404、410 时断言 `expect(await screen.findByText('文件已过期或不存在')).toBeTruthy()`。
- [ ] **2. 红灯** `npm --prefix frontend run test -- --run src/SandboxFiles.test.tsx`，确认组件缺失。
- [ ] **3. 实现** 在 ToolCall 中沿用执行中和失败状态，成功的 run_python 才渲染 SandboxFiles。展示转义的名称及大小。只允许本站指定 UUID 路由和匹配文件名。点击时调用现有 apiFetch，成功后以 Blob 下载并释放临时 URL。历史以已保存回执渲染，无轮询。旧卡片在任务 8 移除。
- [ ] **4. 绿灯** 重跑第 2 步及 `npm --prefix frontend run build`，两者退出码为 0。
- [ ] **5. 提交** `feat(ui): show downloadable files on completed Python calls`。

### Task 7 — 用真实 K8s 与 MinIO 验证最小业务

**Files** 新建 `AT/sandbox/OneShotSandboxIT.java`。修改 `D/README.md`、`D/docker-compose.minio.yml`、`.env.example`，沿用任务 3 的 RBAC 和网络策略。

**Interfaces** 使用实际 ToolCallback、真实 runner、私有 MinIO 和下载控制器，测试中构造专用用户的 ToolContext，无需外部模型、指标平台或数据库。IT 显式点名执行，缺少依赖时报告失败，不计为通过。

- [ ] **1. 测试** 第一次调用运行下列样例，断言 `assertEquals("100 行\n", result.stdout())`、`assertEquals(1, result.files().size())`。等待并核实本次 Pod 和 ConfigMap 消失，再以同一用户下载，逐行比较 i 与 i² 的 100 行预期字节。换用户请求同一链接必须为 404。第二次调用断言 `assert not Path('/work/output/result.txt').exists()`，并验证未注入 S3 密钥及服务账号令牌。

```python
from pathlib import Path
Path('/work/output/result.txt').write_text(
    ''.join(f'{i},{i*i}\n' for i in range(1, 101)), encoding='utf-8')
print('100 行')
```

- [ ] **2. 红灯** `Test-SandboxModule app 'OneShotSandboxIT'`，在隔离的本地测试配置下记录缺失的部署条件，禁止指向生产集群。
- [ ] **3. 配置** 文档列出 app.sandbox.enabled、app.sandbox.k8s.kubeconfig、image、storage-endpoint 及 app.sandbox.storage 下 endpoint、bucket、region、path-style-access 和凭据。只提供占位值。Java 用宿主机地址，Pod 用集群可达地址。迁移期间本地关闭 app.export.enabled。MinIO 初始化与已有 bucket 均只为 sandbox/ 前缀添加 7 天过期规则，重复运行不新增重复规则，不覆盖其他策略。
- [ ] **4. 部署验证** 用 `kubectl --kubeconfig output/local-sandbox/kubeconfig get nodes` 确认本地目标。若沿用现有 kind 集群，执行 `kind load docker-image data-agent/python-sandbox:local --name agent-sandbox`。按 README 配置实际 MinIO 目标和凭据，应用 D 下两个 YAML。验证 DNS 与 MinIO 正常、其他出口受限。CNI 不实施策略时记录隔离未通过。使用 `mc ilm rule ls` 对照目标 bucket 核对过期前缀与天数。
- [ ] **5. 绿灯** 重跑第 2 步，确认实际执行测试数量大于 0、无跳过。再经聊天发送“用 Python 把 1 到 100 及其平方写入 result.txt”，验证一次调用、立即可下载、刷新后仍可下载。脚本异常和短超时各跑一次，检查无虚假成功链接，按 runId 查无残留 Pod 或 ConfigMap。仅清理测试前缀。
- [ ] **6. 提交** `test(sandbox): verify one-shot execution and downloads on local Kubernetes`。

### Task 8 — 移除旧 Excel 链路并回归

**Files** 按以下清单限定删除范围。普通查询和其他工具保留。旧的测试替身仅在没有其他调用方时随对应实现删除。

| 范围 | 删除或调整 |
|---|---|
| A、AT | 删除 export 包、config/ExportConfiguration.java、api/ExportController.java、AT/api 的 ExportControllerTest、ExportControllerTestConfiguration、ExportControllerTestObjectStore 和 OwnedExportJobTestPersistence。修改 config/ChatConfiguration.java 的导出提示 |
| S、ST、M | 移除 SandboxJobRunner、KubernetesJobSandboxRunner 及旧实现测试，保留新执行器。SandboxConfiguration 和测试只认新开关。删除 M/export、M/config/ExportStorageProperties.java、M/sandbox 下旧 SandboxJobState、SandboxJobStatus。更新 SandboxK8sProperties 默认镜像及旧说明 |
| T、TT | 移除 export 包和对应测试、`backend/tool/src/main/resources/metric-platform/export-excel.schema.json`。清理 metric/DeployedQueryClient.java 的流式导出方法、metric/QueryRowStreamConsumer.java 和 M/metric/QueryColumnMetadata.java。同步修改 QuerySqlTool、QueryMetricsTool、`backend/tool/src/main/resources/metric-platform/` 下的 query-sql.schema.json、query-metrics.schema.json 和 TT/metric/QueryToolModeContractTest.java |
| P、PT | 删除 entity/ExportJobEntity.java、mapper/ExportJobMapper.java、service/ExportJobPersistenceService.java 和 PT/service 的 ExportJobPersistenceServiceTest、InMemoryExportJobStore、MutableClock。保留 V27__excel_export_job.sql |
| F、镜像 | 删除 ExportTaskCard.tsx，清理 App.tsx、api.ts、types.ts 的导出回执、轮询和类型。删除 `sandbox/excel-formatter/` 的旧镜像、SDK 和测试，保留新镜像 |

**Interfaces** 对话工具集合保留 run_python、query_sql、query_metrics，移除 export_excel。停止提供 /api/exports 路由。旧下载链接失效，历史原始回执仍可查看。

- [ ] **1. 切换检查** 先核对任务 7 结果。部署旧版本停止接受新导出后，确认没有 PENDING、EXPORTING_DATA 或 FORMATTING 的在途任务再切换。旧表、旧对象和对话不得删除。旧链接若必须继续工作，先调整范围。
- [ ] **2. 测试** 更新 QueryToolModeContractTest，断言 `assertEquals(Set.of("PREVIEW"), sqlModes)`、`assertEquals(Set.of("QUERY", "EXPLAIN"), metricModes)`，保留预览上限 100000 和旧 FULL_QUERY 输入拒绝测试。PythonSandboxConfigurationTest 校验 `assertFalse(toolNames.contains("export_excel"))`，开关打开时 run_python 恰好一个。
- [ ] **3. 红灯** `Test-SandboxModule app 'QueryToolModeContractTest,PythonSandboxConfigurationTest'`，确认旧模式仍暴露。
- [ ] **4. 清理** 按清单删除专属代码，修正装配、提示词与 schema。清理失去引用的依赖和导入，保留 Fabric8、AWS S3 SDK 和正常查询方法。仅保留新开关，默认关闭。建议默认镜像为 data-agent/python-sandbox:local，本地与正式环境可显式指定标签。
- [ ] **5. 查残留** `git grep -n -E 'export_excel|app\.export\.|/api/exports|agent_excel_sdk|excel-formatter|FULL_QUERY' -- backend frontend/src deploy/local-k8s sandbox .env.example`。只允许明确验证旧功能下线的测试引用。核对 V27 未修改，部署说明不再引导开启旧导出。
- [ ] **6. 绿灯** 执行 `mvn clean test`、`npm --prefix frontend run test -- --run`、`npm --prefix frontend run build`，重跑任务 1、2 的镜像测试与任务 7 的 OneShotSandboxIT。确认普通预览查询、指标查询、登录和对话仍可用，失败与阻塞分别报告。
- [ ] **7. 提交** `refactor(export): retire Excel-only pipeline and polling UI`。

## 交付检查

- [ ] 记录实际工具结果、下载内容比对、工作区隔离、权限与清理证据，隐去敏感配置。单元测试、真实集群联调、聊天验证分别报告。
- [ ] 交付配置迁移与旧下载失效说明。回退使用上一版应用、镜像和相应配置，旧表与对象仍保留。不重写 Git 历史，不删除 bucket。
