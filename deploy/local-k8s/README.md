# 本地 K8s + MinIO 联调指南（方式 2）

本目录用于通过 Docker Desktop / OrbStack / `kind` 联调 K8s `Job` 沙箱链路。

## 1. 启动本地 MinIO（S3 兼容存储）

```bash
docker compose -f deploy/local-k8s/docker-compose.minio.yml up -d
```

MinIO API：`http://127.0.0.1:9000`，控制台：`http://127.0.0.1:9001`（默认账号/密码 `minioadmin` / `minioadmin`，自动创建 `data-agent-exports` bucket）。

## 2. 构建 Python 沙箱镜像

```bash
docker build -t data-agent/excel-sandbox:latest sandbox/excel-formatter
```

如果使用 `kind`，执行加载镜像：

```bash
kind load docker-image data-agent/excel-sandbox:latest
```

（OrbStack / Docker Desktop 内置 K8s 可直接使用本机镜像，无需额外加载。）

## 3. 初始化 `agent-sandbox` 命名空间与 RBAC

```bash
kubectl apply -f deploy/local-k8s/namespace-and-rbac.yaml
# 如需在支持 NetworkPolicy 的 CNI 下测试网络隔离（按需调整 CIDR）：
# kubectl apply -f deploy/local-k8s/network-policy.yaml
```

## 4. 启动 Spring Boot 后端并开启导出特性

```bash
APP_EXPORT_ENABLED=true \
APP_EXPORT_STORAGE_ENDPOINT=http://host.docker.internal:9000 \
APP_SANDBOX_K8S_KUBECONFIG=$HOME/.kube/config \
sh ./mvnw -pl backend/app spring-boot:run
```

若本机 Java 进程和 Pod 使用不同的 MinIO 地址，分别设置：

```properties
app.export.storage.endpoint=http://127.0.0.1:9000
app.sandbox.k8s.storage-endpoint=http://host.docker.internal:9000
```

未设置 `app.sandbox.k8s.storage-endpoint` 时，Pod 继续使用 `app.export.storage.endpoint`。

## 当前 Windows 开发机

本机使用 Docker Desktop 和名为 `agent-sandbox` 的 kind 集群。机器配置已写入被 Git 忽略的 `.env`；kubeconfig、启动脚本和测试产物位于 `output/local-sandbox/`。

- 前端：`http://127.0.0.1:5173`
- 后端：`http://127.0.0.1:8080`，健康检查 `/actuator/health`
- MinIO API：`http://127.0.0.1:9000`；控制台：`http://127.0.0.1:9001`
- MinIO 本地开发账号：`minioadmin` / `minioadmin`，端口仅绑定本机。
- 沙箱镜像：`data-agent/excel-sandbox:local`
- MinIO 镜像：`data-agent/minio:local`，从官方 `RELEASE.2025-10-15T17-29-55Z` 源码构建；Dockerfile 和源码归档保存在 `output/local-sandbox/minio-build/`，避免依赖本次无法拉取的预构建镜像。

在项目根目录检查依赖、启动已停止的服务：

```powershell
kubectl --kubeconfig output/local-sandbox/kubeconfig get nodes
docker compose -p agent-sandbox -f output/local-sandbox/compose.yaml up -d
# 后端未运行时执行；修改 Java 代码后先运行 mvn clean package。
./output/local-sandbox/start-backend.ps1
# 前端未运行时执行。
npm --prefix frontend run dev
```

后端和前端日志、进程号分别保存为 `output/local-sandbox/backend*.log` / `backend.pid`、`frontend*.log` / `frontend.pid`。`sandbox-smoke.xlsx` 是真实 K8s Job 生成的示例，`api-download.xlsx` 是经过后端鉴权下载的同一文件。测试使用专门的样例 CSV 和测试账号，不依赖指标平台的业务查询。
