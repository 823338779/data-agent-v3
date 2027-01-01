# 远程 Docker Python 沙箱

后端通过双向 TLS 连接独立的 Linux Docker Engine，直接创建一次性容器，不依赖 Kubernetes。
要求 Docker Engine 26+（支持 API v1.45），后端 Java 17+。沙箱默认关闭。

## 1. 准备远程 Engine 和客户端证书

按 [Docker 官方双向 TLS 配置](https://docs.docker.com/engine/security/protect-access/#use-tls-https-to-protect-the-docker-daemon-socket)
为专用 Docker 主机配置服务端证书和客户端 CA 验证。服务端证书的 SAN 必须包含后端连接时使用的域名或 IP；
客户端证书必须允许 clientAuth。仅让后端所在网络访问 TLS 端口（通常 2376），不要开放无认证的 2375。
Docker daemon 的 `hosts` 配置不能与 systemd 启动参数重复；按实际服务配置设置监听地址。

后端从 PKCS12 文件加载客户端身份及服务端 CA。在持有已签发证书的机器上运行以下命令，交互输入密码：

```sh
openssl pkcs12 -export -in client-cert.pem -inkey client-key.pem -certfile ca.pem -name sandbox-client -out client.p12
keytool -importcert -alias docker-ca -file ca.pem -keystore trust.p12 -storetype PKCS12
```

把 `client.p12`、`trust.p12` 放到后端可读的私有目录，密码通过环境变量注入。
这些证书允许控制远端 Docker Engine，只能交给后端，不能写入脚本、镜像或挂载给沙箱容器。
本实现不会关闭服务端证书或主机名校验。

## 2. 在远端准备镜像和对象存储

在 Docker 主机上的仓库根目录构建镜像；也可以在 CI 构建、推送到仓库，再在远端预先拉取。
后端不会自动拉取镜像，配置的镜像名必须在远端存在。

```sh
docker build -t data-agent/python-sandbox:local sandbox/python-runner
docker compose -f deploy/docker-sandbox/docker-compose.minio.yml up -d
docker compose -f deploy/docker-sandbox/docker-compose.minio.yml logs minio-init
```

此 Compose 仅用于开发，沿用本地 MinIO 开发账号 `minioadmin`，创建私有 `data-agent-exports` 桶，
给 `sandbox/` 前缀设置 7 天生命周期；应看到 `Verified sandbox/ lifecycle: 7 days`。
MinIO 与上传容器使用 `data-agent-sandbox-storage` 内部网络，上传地址为 `http://minio:9000`。
脚本容器始终使用 `network=none`。

MinIO API 默认只监听 Docker 主机的 `127.0.0.1:9000`。后端在另一台机器时，
可在启动 Compose 前将 `SANDBOX_MINIO_BIND_ADDRESS` 设为主机的私网 IP，并只允许后端访问；
或直接使用已有的私有 S3/MinIO。控制台仍仅监听 `127.0.0.1:9001`。
生产环境应更换开发凭据，并把上传账号权限限制到目标桶的 `sandbox/` 前缀。

生产环境采用异步复制和人工切换时，参见 [MinIO 主备部署与切换](minio-failover.md)。

## 3. 配置后端

在运行后端的机器上设置环境变量（以下为 shell 示例，替换地址和路径）：

```sh
export APP_SANDBOX_ENABLED=true
export SANDBOX_DOCKER_HOST=https://docker.example.internal:2376
export SANDBOX_DOCKER_KEY_STORE=/run/secrets/docker/client.p12
export SANDBOX_DOCKER_TRUST_STORE=/run/secrets/docker/trust.p12
# 从私密配置注入，以下两项不应写入版本库或日志
export SANDBOX_DOCKER_KEY_STORE_PASSWORD=...
export SANDBOX_DOCKER_TRUST_STORE_PASSWORD=...
export SANDBOX_DOCKER_STORAGE_ENDPOINT=http://minio:9000
export SANDBOX_DOCKER_UPLOADER_NETWORK=data-agent-sandbox-storage
export APP_SANDBOX_STORAGE_ENDPOINT=http://docker.example.internal:9000
export APP_SANDBOX_STORAGE_ACCESS_KEY=sandbox-backend
export APP_SANDBOX_STORAGE_SECRET_KEY=sandbox-backend-secret
export SANDBOX_STORAGE_STS_ENDPOINT=http://docker.example.internal:9000
export SANDBOX_STORAGE_STS_ACCESS_KEY=sandbox-sts-issuer
export SANDBOX_STORAGE_STS_SECRET_KEY=sandbox-sts-issuer-secret
export SANDBOX_MOUNT_ENDPOINT=https://docker.example.internal:8443
export SANDBOX_MOUNT_KEY_STORE=/run/secrets/mount/client.p12
export SANDBOX_MOUNT_TRUST_STORE=/run/secrets/mount/trust.p12
export SANDBOX_MOUNT_KEY_STORE_PASSWORD=...
export SANDBOX_MOUNT_TRUST_STORE_PASSWORD=...
```

### 3.1 在 Docker 宿主机运行受信任挂载服务（`sandbox/mount-service/`）

1. 在 Linux Docker 宿主机安装 `rclone` 与 `fuse3`，并在 `/etc/fuse.conf` 中取消 `user_allow_other` 注释。
2. 创建专用非 root 宿主机用户（例如 `sandbox-mount`），不要将其加入 `docker` 组（服务不访问 `/var/run/docker.sock`）。
3. 准备宿主机服务端证书、私钥和后端客户端 CA 证书，启动 `sandbox/mount-service/server.py`：

```sh
export S3_ENDPOINT=http://127.0.0.1:9000
export S3_BUCKET=data-agent-exports
export S3_REGION=us-east-1
export S3_PATH_STYLE=true
export STATE_DIR=/var/lib/sandbox-mount/state
export MOUNT_BASE_DIR=/var/lib/sandbox-mount/runs
export TLS_CERT=/run/secrets/mount-server/server.pem
export TLS_KEY=/run/secrets/mount-server/server-key.pem
export TLS_CLIENT_CA=/run/secrets/mount-server/ca.pem
python3 sandbox/mount-service/server.py
```

4. 若出现 VFS 回写失败、超时或服务异常重启，挂载服务会将对应记录标为 `RECOVERY_REQUIRED` 并保留缓存与会话锁，可通过宿主机本机运维 CLI 排查与恢复：

```sh
python3 sandbox/mount-service/cli.py inspect
python3 sandbox/mount-service/cli.py flush --run-id <runId> --credentials-file /run/secrets/recovery-creds.json
python3 sandbox/mount-service/cli.py unlock --run-id <runId>
```

后端地址 `app.sandbox.storage.endpoint` 和上传容器地址 `app.sandbox.docker.storage-endpoint` 可以不同。
桶、region、path-style-access 和保留时间沿用 `app.sandbox.storage.*`；实际对象存储生命周期需同步设置。
后端会在对象满 7 天（或配置的 retention-days）后拒绝下载；对象存储负责异步回收。

`app.sandbox.docker` 的资源默认值：

| 配置 | 默认值 | 含义 |
| --- | --- | --- |
| image | data-agent/python-sandbox:local | 远端已存在的 Python 3.12 镜像 |
| active-deadline-seconds | 1800 | 创建、执行、上传和日志读取共用的总期限 |
| request-timeout-seconds | 10 | 单次 Engine 请求及每次清理请求上限 |
| nano-cpus | 2000000000 | 每容器 2 核 |
| memory-bytes | 2147483648 | 每容器 2 GiB，禁止额外 swap |
| pids-limit | 128 | 每容器进程数上限 |
| tmp-size-bytes | 67108864 | 每容器 `/tmp` 大小 64 MiB |
| uploader-network | bridge | 上传容器网络；开发 Compose 需设为 data-agent-sandbox-storage |

## 4. 验证

普通对话可要求“用 Python 把 1 到 100 及其平方写入 result.txt”。
每次调用仅接受不超过 64 KiB 的脚本，stdout、stderr 各保留 8 KiB。
仅上传 `/work/output` 顶层普通文件，最多 10 个，单个 10 MiB、合计 20 MiB。
成功后容器和工作卷已删除；下载仍通过当前登录用户身份访问 S3，聊天历史中的链接保持可用。

```sh
mvn -pl backend/app -am '-Dtest=*Sandbox*Test,DockerPythonJobRunnerTest,RunPythonToolTest' '-Dsurefire.failIfNoSpecifiedTests=false' test
docker run --rm --mount "type=bind,source=<仓库绝对路径>/sandbox/python-runner,target=/tests,readonly" -w /tests --entrypoint python3 data-agent/python-sandbox:local -m unittest discover -s tests
```

真实 Engine 端到端测试只在专用测试环境显式运行，环境中不能有其他沙箱任务。
设置以下 `SANDBOX_TEST_*` 变量，值对应上述部署配置：

```text
SANDBOX_TEST_DOCKER_HOST
SANDBOX_TEST_DOCKER_KEY_STORE
SANDBOX_TEST_DOCKER_KEY_STORE_PASSWORD
SANDBOX_TEST_DOCKER_TRUST_STORE
SANDBOX_TEST_DOCKER_TRUST_STORE_PASSWORD
SANDBOX_TEST_DOCKER_IMAGE
SANDBOX_TEST_DOCKER_STORAGE_ENDPOINT
SANDBOX_TEST_DOCKER_UPLOADER_NETWORK
SANDBOX_TEST_S3_ENDPOINT
SANDBOX_TEST_S3_BUCKET
SANDBOX_TEST_S3_ACCESS_KEY
SANDBOX_TEST_S3_SECRET_KEY
```

```sh
mvn -pl backend/app -am '-Dtest=OneShotSandboxIT' '-Dsurefire.failIfNoSpecifiedTests=false' test
```

测试验证真实文件内容、容器删除后下载、跨用户隔离、新目录、脚本无网络/无凭据/无 Docker socket、
脚本只读、输出截断、脚本失败和超时清理。它只删除自己创建的文件和执行资源。

## 隔离与清理边界

执行容器使用 UID 10001，上传容器使用 UID 10002；根文件系统只读、丢弃全部 capabilities、禁止权限提升。
归档通过 Engine API 传入远端命名卷，脚本及卷顶层归 root 所有，执行用户只能写输出目录。
上传容器在执行容器退出后才创建，只读挂载工作卷，只有它接收 S3 凭据。
两个容器均不挂载主机目录或 Docker socket。容器共享 Docker 主机内核，按实际威胁模型选择专用主机和运行时。

上传大小限制在脚本退出后校验，**不等于运行期间的磁盘配额**；命名卷使用 Docker 主机磁盘。
应为专用 Docker 数据盘设置存储容量/配额和监控。`/tmp` 的 tmpfs 大小以及内存、CPU、PID 限制由 Engine 执行。

正常结束、失败、超时和线程中断均按执行 ID 强制删除容器，再删除卷；失败时后端还会删除已上传的部分对象。
清理请求有独立超时，不受已经耗尽的执行期限影响。清理失败只记录资源路径，不记录 Engine 响应正文或上传凭据。
Docker 不提供 Kubernetes Job 的 activeDeadline/TTL；后端异常退出、断网或 Engine 故障时可能留下资源，
需要恢复连接后按标签检查，再针对已确认失效的执行 ID 清理。不要在还有活动任务时批量删除。

```sh
docker ps -a --filter label=app=data-agent-python-sandbox
docker volume ls --filter label=app=data-agent-python-sandbox
# 先确认该执行已失效，再替换下面的执行 ID
docker rm -f python-<runId>-uploader python-<runId>-runner
docker volume rm python-<runId>
```

迁移前让旧 Kubernetes 任务结束，再切换应用和配置；历史 S3 文件及下载路由保持兼容。
旧 `app.sandbox.k8s.*`、kubeconfig、Namespace/RBAC/NetworkPolicy 清单已不再使用。
