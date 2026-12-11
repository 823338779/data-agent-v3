package com.dataagent.tool.export;

import com.dataagent.model.export.CreateExportJobRequest;
import com.dataagent.model.git.GitRepositoryException;

import com.dataagent.model.account.AccountException;
import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.agent.AgentRunContext;
import com.dataagent.model.export.ExportFetchMode;
import com.dataagent.model.export.ExportSourceType;
import com.dataagent.tool.git.GiteaClient;
import com.dataagent.tool.metric.DeployedQueryClient;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.execution.ToolExecutionException;
import org.springframework.core.io.ClassPathResource;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.function.Function;
import java.util.regex.Pattern;

/** 提交百万～千万级异步 Excel 导出与 K8s 沙箱排版任务的工具。 */
public final class ExportExcelTool implements ToolCallback {

    private static final Pattern SAFE_FILE_NAME = Pattern.compile("^[\\p{L}\\p{N}._ ()（）+,\\-]{1,200}$");

    private final ToolDefinition definition;
    private final DeployedQueryClient queryClient;
    private final Function<UUID, String> platformTokenProvider;
    private final GiteaClient giteaClient;
    private final ExportJobCreator jobCreator;

    public ExportExcelTool(DeployedQueryClient queryClient, Function<UUID, String> platformTokenProvider,
            GiteaClient giteaClient, ExportJobCreator jobCreator) throws IOException {
        this.queryClient = queryClient;
        this.platformTokenProvider = platformTokenProvider;
        this.giteaClient = giteaClient;
        this.jobCreator = jobCreator;
        this.definition = ToolDefinition.builder()
                .name("export_excel")
                .description("提交大规模（百万～千万行）异步 Excel 导出与 K8s 沙箱排版任务，立即返回 jobId 供前端展示进度与下载。"
                        + "调用前须先用 query_sql(mode=PREVIEW) 或 query_metrics(mode=QUERY) 小样本核对 SQL 与口径。"
                        + "所有计算留在 SQL 完成，formatScript 仅调用内置 agent_excel_sdk 做排版美化，严禁二次计算。\n"
                        + "沙箱路径：输入 /work/input（只读），输出 /work/output（可写）。\n"
                        + "SDK 用法：from agent_excel_sdk import ExportPipeline, TitleBlock, ColumnStyle, ConditionalRule, SummarySheetSpec, ChartSpec\n"
                        + "主题可选：business_blue | minimal_slate | finance。\n"
                        + "最小示例：p = ExportPipeline('/work/input', '/work/output', 'report.xlsx', theme='business_blue'); "
                        + "p.configure(title_block=TitleBlock('标题'), columns={'id': ColumnStyle(title='编号', num_format='@')}); p.run()")
                .inputSchema(DeployedQueryClient.JSON_MAPPER.readTree(
                        new ClassPathResource("metric-platform/export-excel.schema.json")
                                .getContentAsString(StandardCharsets.UTF_8)).toString())
                .build();
    }

    @Override
    public ToolDefinition getToolDefinition() {
        return definition;
    }

    @Override
    public String call(String toolInput) {
        throw error("请从已登录的聊天会话提交 Excel 导出任务。");
    }

    @Override
    public String call(String toolInput, ToolContext context) {
        if (context == null
                || !(context.getContext().get(AccountToolContext.TOOL_CONTEXT_KEY) instanceof AccountToolContext account)
                || !(context.getContext().get(AgentRunContext.SESSION_ID) instanceof String sessionId)
                || sessionId.isBlank()) {
            return call(toolInput);
        }
        ObjectNode arguments = parseArguments(toolInput);
        UUID environmentId = parseUuid(arguments, "environmentId");
        UUID expectedBuildId = parseUuid(arguments, "expectedBuildId");
        ExportSourceType sourceType = parseEnum(ExportSourceType.class, arguments, "sourceType");
        ExportFetchMode fetchMode = arguments.has("fetchMode")
                ? parseEnum(ExportFetchMode.class, arguments, "fetchMode")
                : ExportFetchMode.SINGLE;
        String fileName = requireText(arguments, "fileName").trim();
        if (!SAFE_FILE_NAME.matcher(fileName).matches() || fileName.contains("..")) {
            throw error("fileName 包含非法字符或路径片段。");
        }
        String formatScript = requireText(arguments, "formatScript");

        String platformToken;
        try {
            platformToken = platformTokenProvider.apply(account.userId());
        } catch (AccountException failure) {
            throw error(failure.code() + " " + failure.getMessage());
        }

        String assetKind = sourceType == ExportSourceType.METRIC ? "METRIC" : "DATASET";
        JsonNode deployedAsset;
        try {
            deployedAsset = queryClient.resolveDeployedAsset(
                    environmentId,
                    expectedBuildId,
                    assetKind,
                    target -> sourceType == ExportSourceType.METRIC || matchesRepository(target.path("repository").asString(), account.repositoryName()),
                    platformToken);
        } catch (RuntimeException failure) {
            throw error(failure.getMessage());
        }
        UUID buildId = UUID.fromString(deployedAsset.path("buildId").asString());
        ObjectNode queryPayload = buildQueryPayload(arguments, sourceType, fetchMode);

        UUID jobId = jobCreator.createPendingJob(new CreateExportJobRequest(
                account.userId(),
                sessionId,
                null,
                sourceType,
                environmentId,
                buildId,
                fetchMode,
                DeployedQueryClient.JSON_MAPPER.writeValueAsString(queryPayload),
                fileName,
                formatScript));

        ObjectNode receipt = DeployedQueryClient.JSON_MAPPER.createObjectNode()
                .put("jobId", jobId.toString())
                .put("status", "PENDING")
                .put("fileName", fileName)
                .put("message", "导出任务已提交，数据拉取与排版将在后台异步执行，完成后可在下方卡片下载。");
        return DeployedQueryClient.JSON_MAPPER.writeValueAsString(receipt);
    }

    private ObjectNode buildQueryPayload(ObjectNode arguments, ExportSourceType sourceType, ExportFetchMode fetchMode) {
        if (sourceType == ExportSourceType.METRIC) {
            if (fetchMode != ExportFetchMode.SINGLE) {
                throw error("sourceType=METRIC 仅支持 fetchMode=SINGLE。");
            }
            JsonNode metricQuery = arguments.path("metricQuery");
            if (!metricQuery.isObject()) {
                throw error("sourceType=METRIC 时必须提供 metricQuery 对象。");
            }
            return (ObjectNode) metricQuery.deepCopy();
        }
        String sql = requireText(arguments, "sql");
        ObjectNode payload = DeployedQueryClient.JSON_MAPPER.createObjectNode().put("sql", sql);
        if (fetchMode == ExportFetchMode.KEYSET) {
            payload.put("cursorColumn", requireText(arguments, "cursorColumn"));
            if (arguments.has("batchSize")) {
                payload.put("batchSize", arguments.path("batchSize").asInt());
            }
        } else if (fetchMode == ExportFetchMode.PARTITION) {
            JsonNode slices = arguments.path("sliceValues");
            if (!slices.isArray() || slices.isEmpty()) {
                throw error("fetchMode=PARTITION 时必须提供非空 sliceValues 数组。");
            }
            payload.set("sliceValues", slices.deepCopy());
        }
        return payload;
    }

    private ObjectNode parseArguments(String toolInput) {
        try {
            ObjectNode parsed = DeployedQueryClient.JSON_MAPPER.readValue(toolInput, ObjectNode.class);
            if (parsed == null) {
                throw error("导出参数须为 JSON 对象。");
            }
            return parsed;
        } catch (JacksonException invalid) {
            throw error("导出参数须为 JSON 对象。");
        }
    }

    private UUID parseUuid(ObjectNode node, String field) {
        String raw = requireText(node, field);
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException invalid) {
            throw error("参数 " + field + " 须为合法的 UUID：" + raw);
        }
    }

    private <E extends Enum<E>> E parseEnum(Class<E> enumType, ObjectNode node, String field) {
        String raw = requireText(node, field);
        try {
            return Enum.valueOf(enumType, raw);
        } catch (IllegalArgumentException invalid) {
            throw error("参数 " + field + " 取值不合法：" + raw);
        }
    }

    private String requireText(ObjectNode node, String field) {
        JsonNode value = node.path(field);
        if (!value.isString() || value.asString().isBlank()) {
            throw error("缺少必填参数 " + field + "。");
        }
        return value.asString();
    }

    private boolean matchesRepository(String repository, String configuredRepository) {
        if (configuredRepository == null || configuredRepository.isBlank()) {
            throw error("请先在账号设置中绑定模型仓库。");
        }
        try {
            return configuredRepository.equals(giteaClient.repositoryName(repository));
        } catch (GitRepositoryException otherRepository) {
            return false;
        }
    }

    private ToolExecutionException error(String message) {
        return new ToolExecutionException(definition, new IllegalArgumentException(message));
    }
}
