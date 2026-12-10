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
public final class QuerySqlTool extends DeployedQueryTool {
    private static final Set<String> FIELDS = Set.of("environmentId", "expectedBuildId", "sql", "limit");
    private final GiteaClient gitea;

    public QuerySqlTool(String platformUrl, Function<UUID, String> tokenForUser, GiteaClient gitea) throws IOException {
        super("query_sql", "查询数据集明细或执行自定义取数。先核对绑定 Git 仓库的 dbt 模型，按其物理关系和输出列"
                + "生成一条只读 StarRocks SELECT，可含 CTE、JOIN。已定义指标的结构化取数和解释使用 query_metrics。",
                "query-sql.schema.json", platformUrl, tokenForUser);
        this.gitea = gitea;
    }

    @Override
    String query(ObjectNode arguments, String token, AccountToolContext account) {
        for (String field : arguments.propertyNames()) {
            if (!FIELDS.contains(field)) throw error("SQL 查询不支持参数 " + field + "。");
        }
        JsonNode sql = arguments.path("sql");
        if (!sql.isString() || sql.asString().isBlank()
                || sql.asString().codePointCount(0, sql.asString().length()) > 65536) {
            throw error("sql 须为非空的只读 SQL，最多 65536 个字符。");
        }
        JsonNode limit = arguments.path("limit");
        if (!limit.isMissingNode() && (!limit.isIntegralNumber() || !limit.canConvertToInt()
                || limit.intValue() < 1 || limit.intValue() > 10000)) {
            throw error("limit 须为 1 到 10000 的整数。");
        }
        if (account.repository() == null || account.repository().isBlank()) throw error("请先在账号设置中绑定模型仓库。");
        JsonNode asset = deployedAsset(arguments, token, "DATASET",
                target -> matchesRepository(target.path("repository").asString(), account.repository()));
        ObjectNode body = JSON.createObjectNode().put("sql", sql.asString())
                .put("limit", limit.isMissingNode() ? 1000 : limit.intValue());
        return JSON.writeValueAsString(submit(asset, "/sql-queries", body, token));
    }

    private boolean matchesRepository(String repository, String configuredRepository) {
        try {
            return configuredRepository.equals(gitea.repositoryName(repository));
        } catch (GitRepository.GitRepositoryException otherRepository) {
            return false;
        }
    }
}
