package com.dataagent.tool.metric;

import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.git.GitRepositoryException;
import com.dataagent.model.metric.QuerySqlArguments;
import com.dataagent.model.metric.QuerySqlResponse;
import com.dataagent.tool.git.GiteaClient;
import org.springframework.ai.chat.model.ToolContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/** 通过绑定仓库在目标环境发布的数据集执行只读 SQL。 */
public final class QuerySqlTool extends AbstractDeployedQueryTool<QuerySqlArguments, QuerySqlResponse> {
    private static final Set<String> ALLOWED_ARGUMENT_NAMES = Set.of("environmentId", "expectedBuildId", "sql", "mode", "limit");
    private final GiteaClient giteaClient;

    public QuerySqlTool(String platformUrl, Function<UUID, String> platformTokenProvider, GiteaClient giteaClient) throws IOException {
        super(QuerySqlArguments.class, "query_sql", "查询数据集明细或执行自定义取数。先核对绑定 Git 仓库的 dbt 模型，按其物理关系和输出列"
                + "生成一条只读 StarRocks SELECT，可含 CTE、JOIN。只查已部署数据，不验证草稿。续查时把 buildId 传入 expectedBuildId。"
                + "普通预览使用 mode=PREVIEW（默认，limit 上限 100000）。",
                "query-sql.schema.json", platformUrl, platformTokenProvider);
        this.giteaClient = giteaClient;
    }

    @Override
    QuerySqlArguments parseArguments(ObjectNode input) {
        return new QuerySqlArguments(takeText(input, "environmentId"), takeText(input, "expectedBuildId"),
                takeText(input, "sql"), takeText(input, "mode"), takeLimit(input), remainingFields(input));
    }

    @Override
    public QuerySqlResponse execute(QuerySqlArguments input, ToolContext context) {
        AccountToolContext account = account(context);
        String platformToken = platformToken(account);
        for (String field : input.unboundFields().keySet()) {
            if (!ALLOWED_ARGUMENT_NAMES.contains(field)) {
                throw error("SQL 查询不支持参数 " + field + "。");
            }
        }
        String sql = input.sql();
        if (sql == null || sql.isBlank() || sql.codePointCount(0, sql.length()) > 65536) {
            throw error("sql 须为非空的只读 SQL，最多 65536 个字符。");
        }
        JsonNode rawMode = input.unboundFields().get("mode");
        String mode = rawMode == null ? Objects.requireNonNullElse(input.mode(), "PREVIEW") : rawMode.asString();
        if (!"PREVIEW".equals(mode)) {
            throw error("SQL 查询模式须为 PREVIEW。");
        }
        int limit = input.limit() == null ? 1000 : input.limit();
        if (input.unboundFields().containsKey("limit") || limit < 1 || limit > MAX_PREVIEW_LIMIT) {
            throw error("limit 须为 1 到 " + MAX_PREVIEW_LIMIT + " 的整数。");
        }
        if (account.repositoryName() == null || account.repositoryName().isBlank()) {
            throw error("请先在账号设置中绑定模型仓库。");
        }
        JsonNode asset = deployedAsset(input.environmentId(), input.expectedBuildId(), platformToken, "DATASET",
                target -> matchesRepository(target.path("repository").asString(), account.repositoryName()));
        ObjectNode body = JSON_MAPPER.createObjectNode().put("sql", sql).put("limit", limit);
        ObjectNode result = submit(asset, "/sql-queries", body, platformToken);
        return QueryResponseMapper.sql(result);
    }

    private boolean matchesRepository(String repository, String configuredRepository) {
        try {
            return configuredRepository.equals(giteaClient.repositoryName(repository));
        } catch (GitRepositoryException otherRepository) {
            return false;
        }
    }
}
