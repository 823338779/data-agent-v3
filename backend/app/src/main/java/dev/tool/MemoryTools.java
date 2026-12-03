package dev.tool;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.store.Store;
import com.alibaba.cloud.ai.graph.store.StoreItem;
import com.alibaba.cloud.ai.graph.store.StoreSearchRequest;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.ai.util.JsonHelper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiFunction;

import static com.alibaba.cloud.ai.graph.agent.tools.ToolContextConstants.AGENT_CONFIG_CONTEXT_KEY;

/** 通过本轮 RunnableConfig 中的 Store 读写当前用户的跨会话记忆。 */
@Configuration(proxyBeanMethods = false)
public class MemoryTools {
    private static final String SAVE = "saveMemory";
    private static final String GET = "getMemory";
    private static final String DELETE = "deleteMemory";
    private static final int PAGE_SIZE = 20;
    private static final JsonHelper JSON = new JsonHelper();

    private record SaveMemoryRequest(String key, Map<String, Object> value) { }
    private record GetMemoryRequest(@ToolParam(required = false) String key,
                                    @ToolParam(required = false) Integer offset) { }
    private record DeleteMemoryRequest(String key) { }

    /** 保存或整条替换指定记忆；由提示和技能约束显式写入。 */
    @Bean
    ToolCallback saveMemoryTool() {
        return FunctionToolCallback.builder(SAVE,
                (BiFunction<SaveMemoryRequest, ToolContext, Map<String, Object>>) (input, context) ->
                        withMemory(context, (store, namespace) -> {
                            if (input == null || invalidKey(input.key()) || input.value() == null) {
                                return invalidArgument("请提供非空 key 和 JSON 对象 value。");
                            }
                            // 经 JSON 复制嵌套集合，Store 不持有调用参数的可变引用。
                            var value = JSON.fromJsonToMap(JSON.toJson(input.value()));
                            store.putItem(StoreItem.of(namespace, input.key(), value));
                            return Map.of("operation", "saved", "key", input.key(), "value", value);
                        }))
                .description("仅在用户明确要求记住或更正时保存偏好。相同 key 整条替换，修改前先 getMemory。")
                .inputType(SaveMemoryRequest.class).build();
    }

    /** 按 key 读取；省略 key 时稳定分页列出当前用户的全部记忆。 */
    @Bean
    ToolCallback getMemoryTool() {
        return FunctionToolCallback.builder(GET,
                (BiFunction<GetMemoryRequest, ToolContext, Map<String, Object>>) (input, context) ->
                        withMemory(context, (store, namespace) -> {
                            if (input == null || input.offset() != null && input.offset() < 0
                                    || input.key() != null && invalidKey(input.key())) {
                                return invalidArgument("key 须为非空字符串，offset 须为非负整数。");
                            }
                            if (input.key() != null) {
                                return store.getItem(namespace, input.key())
                                        .map(item -> Map.<String, Object>of("operation", "found",
                                                "key", item.getKey(), "value", item.getValue()))
                                        .orElseGet(() -> Map.of("operation", "not_found", "key", input.key()));
                            }
                            int offset = input.offset() == null ? 0 : input.offset();
                            var page = store.searchItems(StoreSearchRequest.builder().namespace(namespace)
                                    .exactNamespace(true).sortFields(List.of("key")).ascending(true)
                                    .offset(offset).limit(PAGE_SIZE).build());
                            var result = new LinkedHashMap<String, Object>();
                            result.put("operation", "listed");
                            result.put("items", page.getItems().stream()
                                    .map(item -> Map.of("key", item.getKey(), "value", item.getValue())).toList());
                            result.put("nextOffset", page.hasMore() ? offset + page.getItems().size() : null);
                            return result;
                        }))
                .description("读取当前 Store。提供 key 查一条；省略 key 从 offset（默认 0）列出 20 条，"
                        + "按 nextOffset 继续，直到 null。未找到表示当前未保存，旧聊天回执不代表当前记忆。")
                .inputType(GetMemoryRequest.class).build();
    }

    /** 只删除用户明确指定且已读取确认的条目。 */
    @Bean
    ToolCallback deleteMemoryTool() {
        return FunctionToolCallback.builder(DELETE,
                (BiFunction<DeleteMemoryRequest, ToolContext, Map<String, Object>>) (input, context) ->
                        withMemory(context, (store, namespace) -> {
                            if (input == null || invalidKey(input.key())) {
                                return invalidArgument("请提供要遗忘的非空 key。");
                            }
                            boolean deleted = store.deleteItem(namespace, input.key());
                            return Map.of("operation", deleted ? "deleted" : "not_found", "key", input.key());
                        }))
                .description("仅在用户明确要求遗忘指定偏好后删除，先用 getMemory 读取确认 key。")
                .inputType(DeleteMemoryRequest.class).build();
    }

    private static Map<String, Object> withMemory(ToolContext context,
            BiFunction<Store, List<String>, Map<String, Object>> action) {
        if (context == null || !(context.getContext().get(AGENT_CONFIG_CONTEXT_KEY) instanceof RunnableConfig config)
                || config.store() == null
                || !(config.metadata("user_id").orElse(null) instanceof String userId) || userId.isBlank()) {
            return Map.of("code", "MISSING_TOOL_CONTEXT", "message", "请从配置了 Store 的聊天轮次调用记忆工具。");
        }
        return action.apply(config.store(), List.of("users", userId, "memories"));
    }

    private static boolean invalidKey(String key) {
        return key == null || key.isBlank();
    }

    private static Map<String, Object> invalidArgument(String message) {
        return Map.of("code", "INVALID_ARGUMENT", "message", message);
    }

    /** 供现有工具记录链路识别记忆工具的参数或上下文错误。 */
    public static boolean failed(String toolName, String result) {
        return switch (toolName) {
            case SAVE, GET, DELETE -> JSON.fromJsonToMap(result).containsKey("code");
            default -> false;
        };
    }
}
