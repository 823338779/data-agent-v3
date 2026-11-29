package com.datagent.tool.git;

import java.util.UUID;

/** 根据会话绑定的环境提供 Git 读取坐标，仅供服务端工具调用。 */
@FunctionalInterface
public interface GitSourceResolver {
    Source resolve(UUID environmentId);

    record Source(
            /** 部署使用的无凭据仓库地址。 */ String repository,
            /** 部署所在的分支短名。 */ String branchName,
            /** 平台当前生效的完整 Git 提交标识。 */ String activeCommitSha,
            /** 平台当前生效的构建标识。 */ UUID activeBuildId) {}
}
