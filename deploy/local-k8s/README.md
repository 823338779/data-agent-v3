# 本地一次性 Python 沙箱

普通对话调用 `run_python`。每次创建一个 Kubernetes Job，脚本只读挂载到 `/work/script/main.py`。Python 初始化容器成功退出后，Kubernetes 才启动独立上传容器，把文件写入私有 MinIO。工具在当前调用内等到成功并列出文件，后端按登录身份下载。聊天历史保留回执，文件默认保留 7 天。

## 适用边界

沙箱默认关闭。下列步骤仅适用于专用本地测试集群和自带的样例脚本。默认容器共用节点内核和 Pod 网络，脚本可以使用 Pod 的网络。实际测试中，本机 kind 集群接受了 NetworkPolicy，但仍能访问专用测试服务。开放给用户前必须在支持策略的集群验证出站限制，并评估独立运行时。可设置 `app.sandbox.k8s.runtime-class-name`。不要把业务数据、令牌或用户凭据写入脚本或 ConfigMap。

## 准备镜像和 MinIO

在仓库根目录运行。已有本地 MinIO 时跳过启动命令，避免占用相同端口。

```powershell
docker build -t data-agent/python-sandbox:local sandbox/python-runner
docker compose -f deploy/local-k8s/docker-compose.minio.yml up -d
docker compose -f deploy/local-k8s/docker-compose.minio.yml logs minio-init
```

开发环境 API 和控制台分别在 127.0.0.1 的 9000、9001 端口。Compose 预置账号仅用于本地，初始化容器创建私有 data-agent-exports 桶，并在 sandbox/ 前缀添加 sandbox-output-7d 过期规则。重跑保留其他规则。已有桶请先确认此前缀可以按 7 天清理。将 S3_ACCESS_KEY、S3_SECRET_KEY 设为本地初始化账号的环境变量，使用以下命令校验或补齐规则。

```powershell
docker run --rm --entrypoint python3 -v "${PWD}/deploy/local-k8s/init_minio.py:/init_minio.py:ro" -e S3_ENDPOINT=http://host.docker.internal:9000 -e S3_ACCESS_KEY -e S3_SECRET_KEY data-agent/python-sandbox:local /init_minio.py
```

应输出 `Verified sandbox/ lifecycle: 7 days`。自定义桶额外传入 S3_BUCKET。MinIO 异步回收对象，后端从 Last-Modified 起满 7 天就会拒绝下载。已被清理的文件返回 404。

## 配置 Kubernetes

```powershell
$env:SANDBOX_TEST_KUBECONFIG = (Resolve-Path output/local-sandbox/kubeconfig).Path
kubectl --kubeconfig $env:SANDBOX_TEST_KUBECONFIG get nodes
kind load docker-image data-agent/python-sandbox:local --name agent-sandbox
kubectl --kubeconfig $env:SANDBOX_TEST_KUBECONFIG apply -f deploy/local-k8s/namespace-and-rbac.yaml
kubectl --kubeconfig $env:SANDBOX_TEST_KUBECONFIG apply -f deploy/local-k8s/network-policy.yaml
```

kind 未加入 PATH 时可使用 `./output/local-sandbox/bin/kind.exe`。确认 kubeconfig 对应本地节点，控制平面本机端口可达。已有自定义 Secret 时只更新角色与策略，保留原有凭据。上传容器的 Secret 名为 sandbox-s3-credentials，键为 S3_ACCESS_KEY 和 S3_SECRET_KEY。部署环境应使用专用账号并限制到 sandbox/ 前缀，避免使用开发凭据。

按实际 DNS 标签、MinIO 地址与端口调整 network-policy.yaml。示例允许 kube-system 下的 CoreDNS 及 192.168.65.254/32 的 TCP 9000。用无凭据的临时测试 Pod 验证解析与 MinIO 访问，并对比带和不带 `app=data-agent-python-sandbox` 标签的 Pod 对自建测试服务的访问。只有带标签的访问被拒绝时才算验证通过。不要在共享集群套用本机地址。

## 测试与对话

```powershell
mvn -pl backend/app -am '-Dtest=OneShotSandboxIT' '-Dsurefire.failIfNoSpecifiedTests=false' test
kubectl --kubeconfig $env:SANDBOX_TEST_KUBECONFIG get jobs,pods,configmaps -n agent-sandbox
```

测试显式使用本地开发配置，要求 API 地址为 127.0.0.1，Pod 可通过 host.docker.internal:9000 访问 MinIO。测试不需要模型或数据库。确认测试未跳过，平方表逐行一致、跨用户下载失败、第二次执行目录全新，并检查超时后按执行 ID 清理的资源。Pod 删除有终止宽限期。

在 `backend/app/src/main/resources/application.properties` 中配置 `app.sandbox.k8s` 和 `app.sandbox.storage`，分别设置 Pod 端 storage-endpoint 和后端 endpoint，配置 bucket、region、path-style-access 和私有凭据。移除旧的 app.export 配置，更新旧镜像名称。只在受控验证环境显式设置 `app.sandbox.enabled=true`。上线切换前让旧任务完成，保留 V27、旧表和历史对象。旧 Excel 下载路由下线后原链接失效。回退使用上一版应用、镜像和配置。

验证示例为“用 Python 把 1 到 100 及其平方写入 result.txt”。脚本不超过 64 KiB，stdout 和 stderr 各保留 8 KiB。仅上传 /work/output 顶层普通文件，最多 10 个，单个 10 MiB，合计 20 MiB。确认只调用一次工具，下载内容和对话刷新后的下载内容一致。
