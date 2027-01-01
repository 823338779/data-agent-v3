# MinIO 主备部署与人工切换

两个独立站点使用异步站点复制。业务入口只指向当前主站。主站突然损坏时，已经返回成功的写入也可能尚未复制。最近的新增、覆盖或删除可能在备站缺失。

## 部署

1. 在不同故障域部署两个独立的 MinIO 集群，固定兼容的服务端和 mc 版本。首次建立复制时仅主站允许已有数据，备站须为空。配置互通的站点地址和一致的身份源。站点复制覆盖整个部署，启用前检查其他桶和账号的复制范围。
2. 在受控管理机上配置指向各站点直连地址的 mc 别名 primary 和 standby。建立复制后检查站点和复制状态。

```sh
mc admin replicate add primary standby
mc admin replicate info primary
mc admin replicate status primary
mc admin replicate status standby
```

3. 在两站分别检查 data-agent-exports 的生命周期。现有 sandbox/ 产物保留 7 天。站点复制会启用版本控制，需单独管理旧版本和删除标记。计划中的 {userId}/{sessionId}/workspaces/ 使用独立保留策略。
4. 将 Java 的 APP_SANDBOX_STORAGE_ENDPOINT 和上传容器的 SANDBOX_DOCKER_STORAGE_ENDPOINT 指向同一 HTTPS 业务入口。确认 Docker 上传网络可解析并连接该入口，代理保留签名所需的 Host 和请求路径。当前开发配置使用内部网络和 minio 服务名，生产环境需单独配置连通性。
5. 使用非 root 服务身份。当前上传容器使用后端配置的存储账号。计划中的会话挂载由宿主机组件使用限定到单个会话前缀的 STS 凭证，Python 容器保持无网络、无凭证。

## 切换与恢复

1. 暂停新任务和所有业务写入。能正常停机时等待执行和上传结束，确认挂载缓存已回写。隔离旧主站的业务写入路径，包括已有连接。无法确认旧主停止写入时继续暂停。
2. 检查备站复制状态、最近的导出文件和已知会话文件。主站不可达时记录最后一次确认的复制进度与可能缺失的文件。保留未上传缓存供核对，避免自动重放覆盖新数据。
3. 人工将业务入口切到备站。用测试账号验证上传、下载和删除。启用会话挂载后，重新签发受限凭证并重新挂载，验证同一会话可读写，跨用户和跨会话访问均被拒绝。
4. 恢复任务。对中断的任务先核对已有写入再决定是否重试。旧主恢复后先开放复制链路，核对版本、删除记录和复制积压。确认同步完成后按相同步骤切回。

参考 [站点复制](https://github.com/minio/minio/blob/master/docs/site-replication/README.md) 和 [复制状态命令](https://docs.min.io/aistor/reference/cli/admin/mc-admin-replicate/)。
