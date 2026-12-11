# 本地 K8s + MinIO 联调指南（方式 2）

本目录用于在 macOS（OrbStack / Docker Desktop K8s / `kind`）上完整模拟生产 K8s `Job` 沙箱链路。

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

> 说明：若本机 Java 进程访问 MinIO 走 `http://127.0.0.1:9000` 而 K8s Pod 访问宿主机 MinIO 走 `http://host.docker.internal:9000`，可按本机网络环境保持两处可达一致（或直接把 MinIO 也部署到 K8s 内使用 Service DNS）。
