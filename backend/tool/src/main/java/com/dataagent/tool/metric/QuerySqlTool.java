package com.dataagent.tool.metric;

import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.git.GitRepositoryException;
import com.dataagent.model.metric.QuerySqlArguments;
import com.dataagent.model.metric.QuerySqlResponse;
import com.dataagent.tool.git.GiteaClient;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

/** 通过绑定仓库在目标环境发布的数据集执行只读 SQL。 */
public final class QuerySqlTool extends AbstractDeployedQueryTool<QuerySqlArguments, QuerySqlResponse> {
    private static final ToolDefinition DEFINITION = ToolDefinition.builder().name("query_sql")
            .description("通过当前账号绑定的 dbt 模型查询数据集明细或执行自定义取数。先核对模型的物理关系和输出列。只查已部署数据，不验证草稿。")
            .inputSchema(inputSchema()).build();
    private static final Set<String> ALLOWED_ARGUMENT_NAMES = Set.of("environmentId", "expectedBuildId", "sql", "mode", "limit");
    private final GiteaClient giteaClient;

    public QuerySqlTool(String platformUrl, Function<UUID, String> platformTokenProvider, GiteaClient giteaClient) {
        super(DEFINITION, platformUrl, platformTokenProvider);
        this.giteaClient = giteaClient;
    }

    private static String inputSchema() {
        ObjectNode schema = JSON_MAPPER.readTree(JsonSchemaGenerator.generateForType(QuerySqlArguments.class)).asObject();
        schema.at("/properties/limit").asObject().put("default", DEFAULT_LIMIT);
        // 生成器将单选枚举写为 const，保留调用方使用的 enum 形式。
        ObjectNode mode = schema.at("/properties/mode").asObject();
        mode.putArray("enum").add(mode.remove("const"));
        return schema.toString();
    }

    @Override
    protected QuerySqlArguments parse(String input) {
        QueryArgumentReader args = new QueryArgumentReader(input, getToolDefinition());
        return new QuerySqlArguments(args.takeText("environmentId"), args.takeText("expectedBuildId"),
                args.takeText("sql"), args.takeText("mode"), args.takeLimit(), args.remainingFields());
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
        int limit = input.limit() == null ? DEFAULT_LIMIT : input.limit();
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
