package com.datagent.assets;

import static com.datagent.assets.MetricPlatformTransport.invalidResponse;

import com.datagent.tool.asset.PlatformAssetClient;
import com.datagent.tool.git.GitSourceResolver.Source;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;
import tools.jackson.databind.JsonNode;

/** 按平台 MCP 契约读取租户可见环境及生效部署来源。 */
@Component
@RequiredArgsConstructor
public class MetricPlatformClient implements PlatformAssetClient {
    private static final String ENVIRONMENTS = "list_query_environments", SOURCE = "get_query_environment_source";
    private static final String ITEMS = "items", NAME = "name", ENV_ID = "environmentId";
    private static final String STATE = "state", READY = "READY", UNDEPLOYED = "UNDEPLOYED", UNAVAILABLE = "UNAVAILABLE";
    private static final String REPO = "repository", BRANCH = "branchName", SHA = "activeCommitSha", ACTIVE = "activeBuildId";
    private static final Pattern FULL_SHA = Pattern.compile("[a-f0-9]{40}(?:[a-f0-9]{24})?");

    /** 使用只读账号执行平台工具的传输端口。 */
    private final MetricPlatformTransport platform;

    public record Environment(
            /** 绑定到会话的租户环境标识。 */ UUID environmentId,
            /** 对用户展示的平台环境名称。 */ String name) {}

    public List<Environment> environments() {
        // 环境工具一次返回完整清单，尚未部署的可见环境也可以绑定会话。
        JsonNode items = items(platform.call(ENVIRONMENTS, Map.of()));
        List<Environment> environments = new ArrayList<>(items.size());
        for (JsonNode item : items) {
            environments.add(new Environment(uuid(item, ENV_ID), text(item, NAME)));
        }
        return List.copyOf(environments);
    }

    public Source source(UUID environmentId) {
        // 只接受当前会话环境的活动部署，拒绝缩短或畸形的提交号。
        JsonNode source = platform.call(SOURCE, Map.of(ENV_ID, environmentId.toString()));
        String commit = text(source, SHA);
        if (!environmentId.equals(uuid(source, ENV_ID)) || !FULL_SHA.matcher(commit).matches()) throw invalidResponse();
        return new Source(text(source, REPO), text(source, BRANCH), commit, uuid(source, ACTIVE));
    }

    @Override public UUID activeBuild(UUID environmentId) {
        // 同轮复核只读取平台部署事实，Git 工具执行时单独校验远端。
        UUID build = null;
        for (JsonNode item : items(call(ENVIRONMENTS, Map.of()))) {
            if (!environmentId.equals(uuid(item, ENV_ID))) continue;
            String state = text(item, STATE);
            if (UNDEPLOYED.equals(state)) throw new Failure(UNDEPLOYED, "环境尚未部署");
            if (!READY.equals(state) || build != null) throw new Failure(UNAVAILABLE, "无法核实环境的生效构建");
            build = uuid(item, ACTIVE);
        }
        if (build == null) throw new Failure(UNAVAILABLE, "无法核实环境的生效构建");
        return build;
    }

    @Override public JsonNode call(String tool, Map<String, Object> args) {
        // 工具只接收白名单错误码和平台传输层已清理的说明。
        try {
            return platform.call(tool, args);
        } catch (MetricPlatformTransport.ToolFailure error) {
            throw new Failure(error.code(), error.getReason());
        } catch (ResponseStatusException error) {
            throw new Failure(UNAVAILABLE, error.getReason());
        }
    }

    private static JsonNode items(JsonNode parent) {
        JsonNode value = parent.path(ITEMS);
        if (!value.isArray()) throw invalidResponse();
        return value;
    }

    private static String text(JsonNode parent, String key) {
        String value = parent.path(key).stringValue(null);
        if (value == null || value.isBlank()) throw invalidResponse();
        return value;
    }

    private static UUID uuid(JsonNode parent, String key) {
        String value = text(parent, key);
        try {
            UUID uuid = UUID.fromString(value);
            if (!uuid.toString().equalsIgnoreCase(value)) throw invalidResponse();
            return uuid;
        } catch (IllegalArgumentException invalid) {
            throw invalidResponse();
        }
    }
}
