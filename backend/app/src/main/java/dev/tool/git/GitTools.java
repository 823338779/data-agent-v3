package dev.tool.git;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.ObjectReader;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import com.fasterxml.jackson.databind.json.JsonMapper;
import dev.tool.git.GitRepository.Snapshot;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.util.json.JsonParser;
import org.springframework.ai.util.json.schema.JsonSchemaGenerator;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;

/** 每轮创建一组工具；首次调用时锁定提交，后续调用可来自不同的框架线程。 */
public final class GitTools {
    private static final String LIST_NAME = "git_list", SEARCH_NAME = "git_search", READ_NAME = "git_read";
    private static final ObjectMapper INPUTS = JsonMapper.builder()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .withCoercionConfigDefaults(config -> {
                for (var shape : List.of(CoercionInputShape.Integer, CoercionInputShape.Float,
                        CoercionInputShape.String, CoercionInputShape.Boolean)) {
                    config.setCoercion(shape, CoercionAction.Fail);
                }
            }).build();

    private record ListInput(@ToolParam(required = false) String path,
                             @ToolParam(required = false) Integer offset) { }
    private record SearchInput(String query, @ToolParam(required = false) String target,
                               @ToolParam(required = false) String path,
                               @ToolParam(required = false) Integer offset) { }
    private record ReadInput(String path, @ToolParam(required = false) Integer startLine,
                             @ToolParam(required = false) Integer endLine) { }

    private record Operation<T>(ToolDefinition definition, ObjectReader reader,
                                BiFunction<Snapshot, T, Map<String, Object>> execute) {
        Operation(String name, String description, Class<T> type, BiFunction<Snapshot, T, Map<String, Object>> execute) {
            this(ToolDefinition.builder().name(name).description(description)
                            .inputSchema(JsonSchemaGenerator.generateForType(type)).build(),
                    INPUTS.readerFor(type), execute);
        }
    }

    private static final Operation<ListInput> LIST = new Operation<>(LIST_NAME,
            "列出仓库目录的直接子项。path 省略时从根目录开始，续页传回 nextOffset。", ListInput.class,
            (snapshot, input) -> snapshot.list(input.path(), Objects.requireNonNullElse(input.offset(), 0)));
    private static final Operation<SearchInput> SEARCH = new Operation<>(SEARCH_NAME,
            "query 是要逐字匹配的一段原文，通常填一个标识符，如 order_id。target 默认为 content；找文件名时用 path。可用相对路径 path 限定范围，续页传回 nextOffset。若返回 suggestedPath，可用 git_read 读取这个同名文件。",
            SearchInput.class, (snapshot, input) -> snapshot.search(input.query(), input.target(), input.path(),
                    Objects.requireNonNullElse(input.offset(), 0)));
    private static final Operation<ReadInput> READ = new Operation<>(READ_NAME,
            "读取相对路径下的文本。lines 中每项有原始行号 line 和原文 text。startLine 默认 1，endLine 可省略，两端均包含；续读用 nextLine。",
            ReadInput.class, (snapshot, input) -> snapshot.read(input.path(), Objects.requireNonNullElse(input.startLine(), 1),
                    input.endLine()));

    private final GitRepository repository;
    private Snapshot snapshot;

    public GitTools(GitRepository repository) {
        this.repository = repository;
    }

    public List<ToolCallback> callbacks() {
        return List.of(bind(LIST), bind(SEARCH), bind(READ));
    }

    private synchronized Snapshot snapshot() {
        if (snapshot == null) {
            snapshot = repository.open();
        }
        return snapshot;
    }

    private <T> ToolCallback bind(Operation<T> operation) {
        return new ToolCallback() {
            @Override
            public ToolDefinition getToolDefinition() {
                return operation.definition();
            }

            @Override
            public String call(String toolInput, ToolContext toolContext) {
                return call(toolInput);
            }

            @Override
            public String call(String toolInput) {
                T input;
                try {
                    input = toolInput == null ? null : operation.reader().readValue(toolInput);
                } catch (JsonProcessingException invalid) {
                    // 不将反序列化错误中的请求正文或 Java 实现信息返回给模型。
                    input = null;
                }
                if (input == null) {
                    return error("INVALID_ARGUMENT", "请按 " + operation.definition().name() + " 的参数定义提供 JSON 对象。");
                }
                try {
                    return JsonParser.toJson(operation.execute().apply(snapshot(), input));
                } catch (GitRepository.Failure failure) {
                    return error(failure.code, failure.getMessage());
                }
            }
        };
    }

    private synchronized String error(String code, String message) {
        return JsonParser.toJson(snapshot == null ? Map.of("code", code, "message", message)
                : Map.of("code", code, "message", message, "branch", snapshot.branch, "commitSha", snapshot.sha));
    }

    public static boolean failed(String tool, String result) {
        return switch (tool) {
            case LIST_NAME, SEARCH_NAME, READ_NAME -> JsonParser.fromJson(result, JsonNode.class).has("code");
            default -> false;
        };
    }
}
