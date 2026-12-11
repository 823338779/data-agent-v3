package com.dataagent.tool.metric;

import com.dataagent.model.account.AccountToolContext;
import com.dataagent.tool.git.GitRepository;
import com.dataagent.tool.git.GiteaClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/** 通过绑定仓库在目标环境发布的数据集执行只读 SQL。 */
public final class QuerySqlTool extends AbstractDeployedQueryTool {
    private static final Set<String> ALLOWED_ARGUMENT_NAMES = Set.of("environmentId", "expectedBuildId", "sql", "mode", "limit");
    private static final Set<String> ALLOWED_MODES = Set.of("PREVIEW", "FULL_QUERY");
    private final GiteaClient giteaClient;

    public QuerySqlTool(String platformUrl, Function<UUID, String> platformTokenProvider, GiteaClient giteaClient) throws IOException {
        super("query_sql", "查询数据集明细或执行自定义取数。先核对绑定 Git 仓库的 dbt 模型，按其物理关系和输出列"
                + "生成一条只读 StarRocks SELECT，可含 CTE、JOIN。只查已部署数据，不验证草稿。续查时把 buildId 传入 expectedBuildId。"
                + "普通预览使用 mode=PREVIEW（默认，limit 上限 100000）；全量导出 Excel 请使用 export_excel（底层走 FULL_QUERY 流式落盘）。",
                "query-sql.schema.json", platformUrl, platformTokenProvider);
        this.giteaClient = giteaClient;
    }

    @Override
    String query(ObjectNode arguments, String platformToken, AccountToolContext account) {
        for (String field : arguments.propertyNames()) {
            if (!ALLOWED_ARGUMENT_NAMES.contains(field)) {
                throw error("SQL 查询不支持参数 " + field + "。");
            }
        }
        JsonNode sql = arguments.path("sql");
        if (!sql.isString() || sql.asString().isBlank()
                || sql.asString().codePointCount(0, sql.asString().length()) > 65536) {
            throw error("sql 须为非空的只读 SQL，最多 65536 个字符。");
        }
        String mode = arguments.has("mode") ? arguments.path("mode").asString() : "PREVIEW";
        if (!ALLOWED_MODES.contains(mode)) {
            throw error("SQL 查询模式须为 PREVIEW 或 FULL_QUERY。");
        }
        if ("FULL_QUERY".equals(mode)) {
            throw error("FULL_QUERY 全量结果不直接返回给对话上下文，请调用 export_excel 提交异步导出与沙箱排版任务。");
        }
        JsonNode limit = arguments.path("limit");
        if (!limit.isMissingNode() && (!limit.isIntegralNumber() || !limit.canConvertToInt()
                || limit.intValue() < 1 || limit.intValue() > MAX_PREVIEW_LIMIT)) {
            throw error("limit 须为 1 到 " + MAX_PREVIEW_LIMIT + " 的整数。");
        }
        if (account.repositoryName() == null || account.repositoryName().isBlank()) {
            throw error("请先在账号设置中绑定模型仓库。");
        }
        JsonNode asset = deployedAsset(arguments, platformToken, "DATASET",
                target -> matchesRepository(target.path("repository").asString(), account.repositoryName()));
        ObjectNode body = JSON_MAPPER.createObjectNode().put("sql", sql.asString())
                .put("limit", limit.isMissingNode() ? 1000 : limit.intValue());
        return JSON_MAPPER.writeValueAsString(submit(asset, "/sql-queries", body, platformToken));
    }

    private boolean matchesRepository(String repository, String configuredRepository) {
        try {
            return configuredRepository.equals(giteaClient.repositoryName(repository));
        } catch (GitRepository.GitRepositoryException otherRepository) {
            return false;
        }
    }
}
