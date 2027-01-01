# 远程 Docker Python 沙箱

用户已选择后端直接连接远程 Docker Engine，替换 Kubernetes 实现。

## 方案

选择直接调用 Docker Engine HTTPS API，双向 TLS 验证连接。另一个方案是在远端新增沙箱服务，会增加部署和维护成本，本次不采用。

## 执行流程

保留 `PythonJobRunner.run(UUID, String, String)`、`run_python`、S3 文件和下载接口。
每次调用在远端创建一个带执行 ID 标签的命名卷、Python 容器和上传容器。
通过 Docker archive API 把脚本和输出目录传入卷，不绑定后端本地目录。
卷顶层及脚本属于 root，脚本只读；仅输出目录允许执行用户写入。
Python 容器使用 UID 10001、`network=none`，没有 S3 凭据。
成功退出后创建 UID 10002 的上传容器，只读挂载工作卷，配置独立网络及 S3 凭据。
保留现有 stdout/stderr 截断、文件数量和大小限制、用户下载鉴权及保留时间。

两个容器均使用只读根文件系统、丢弃全部 capabilities、no-new-privileges、CPU/内存/PID 限制及有界 `/tmp`。
后端使用同一个总截止时间约束远端请求、轮询及日志读取，结束和中断时强制删除两个容器，再删除卷。
失败回执不包含 Docker API 响应正文，避免上传凭据出现在错误信息中。

## 配置与边界

使用 Linux Docker Engine 26+ 的 API v1.45；镜像预先在远端准备。
客户端使用 PKCS12 密钥库和信任库，配置存于 `app.sandbox.docker`，沙箱继续默认关闭。
删除 Kubernetes 代码、依赖和部署清单；保留并迁移 MinIO 开发配置。
Docker 管理证书只交给后端，不挂载到沙箱。执行容器共享 Docker 主机内核。
命名卷不提供通用写入配额：上传上限不等于运行期磁盘配额，远端应使用专用受限存储。
后端进程被强制结束、主机故障或断网可能留下容器/卷；通过标签排查并清理，不新增后台调度系统。

## 验证

模拟 Engine 验证创建顺序、权限/网络/资源、脚本归档、失败/超时/中断清理、敏感信息不泄漏。
TLS 测试验证客户端证书和服务端身份校验；禁用功能时不读取证书。
迁移端到端测试，覆盖文件内容、跨用户隔离、全新目录和超时清理。
运行相关 Maven 测试和 Python runner/uploader 测试；有可用环境时运行真实容器验证。
