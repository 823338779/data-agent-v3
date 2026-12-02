package com.datagent.tool;

import com.datagent.persistence.SessionMessage;
import com.datagent.tool.git.EditModelFilesTool;
import java.lang.reflect.Type;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.execution.ToolCallResultConverter;
import org.springframework.ai.tool.execution.ToolExecutionException;
import org.springframework.ai.util.JsonHelper;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** 单次业务调用的服务端上下文，包含原始请求、已授权资源、消息及开始通知。 */
public record ToolInvocation(SessionMessage.ToolCall request, Object scope, List<Message> messages,
                             ObjectMapper json, Runnable onStart) {
    private static final String CODE = "code", NOT_AUTHORIZED = "NOT_AUTHORIZED";
    private static final String PROPERTIES = "properties", TYPE = "type", REQUIRED = "required", ITEMS = "items";
    private static final String STRING = "string", INTEGER = "integer", ARRAY = "array", OBJECT = "object";
    public static final String KEY = "dataAgentInvocation";
    public static final String SUMMARY = "summary", ERROR = "error";

    /** 工具只能从框架的上下文取得当前运行的授权资源。 */
    public static ToolInvocation from(ToolContext context) {
        if (context != null && context.getContext().get(KEY) instanceof ToolInvocation invocation) return invocation;
        throw new IllegalStateException("工具缺少运行上下文");
    }

    public ToolContext context() {
        return new ToolContext(Map.of(KEY, this));
    }

    public void started() {
        onStart.run();
    }

    public ToolResultPart success(Object payload) {
        return request.resultPart(json.writeValueAsString(payload), true);
    }

    public ToolResultPart failed(String reason) {
        return failed(Map.of(ERROR, reason));
    }

    public ToolResultPart failed(Map<String, String> payload) {
        return request.resultPart(json.writeValueAsString(payload), false);
    }

    /** Spring AI 的字符串回调边界使用既有审计格式传递文本及执行状态。 */
    public static final class ReceiptConverter implements ToolCallResultConverter {
        private static final JsonHelper JSON = new JsonHelper();

        @Override public String convert(Object result, Type returnType) {
            return JSON.toJson(SessionMessage.result((ToolResultPart) result), true);
        }
    }

    /** 对模型的输入错误返回可重试的回执，业务执行异常交给运行事务处理。 */
    public SessionMessage execute(ToolDefinition definition, Function<ToolInvocation, String> nativeCall) {
        JsonNode args;
        try {
            args = json.readTree(request.arguments());
        } catch (JacksonException malformed) {
            return SessionMessage.result(failed("无效的工具参数，请检查格式和取值"));
        }
        try {
            validate(args, json.readTree(definition.inputSchema()));
            return json.readValue(nativeCall.apply(this), SessionMessage.class);
        } catch (ToolExecutionException ex) {
            if (ex.getCause() instanceof SecurityException)
                return SessionMessage.result(failed(Map.of(CODE, NOT_AUTHORIZED, ERROR, "本次请求未授权该操作")));
            if (ex.getCause() instanceof ToolInputException invalid) return invalid(invalid);
            throw ex;
        } catch (ToolInputException invalid) {
            return invalid(invalid);
        }
    }

    private SessionMessage invalid(ToolInputException invalid) {
        String reason = invalid.getMessage();
        if (EditModelFilesTool.NAME.equals(request.name())) {
            reason += System.lineSeparator() + EditModelFilesTool.REPLACE_EXAMPLE;
        }
        return SessionMessage.result(failed(reason));
    }

    private static void validate(JsonNode args, JsonNode schema) {
        // 拒绝未知字段和隐式类型转换，权限和分页字段只接受当前模式公开的形式。
        if (args == null || !args.isObject()) throw new ToolInputException("工具参数与定义不符");
        Set<String> missing = new TreeSet<>();
        for (JsonNode field : schema.path(REQUIRED)) if (!args.has(field.asString())) missing.add(field.asString());
        if (!missing.isEmpty()) throw new ToolInputException("缺少必填参数：" + missing);
        JsonNode properties = schema.path(PROPERTIES);
        for (String field : args.propertyNames()) {
            if (!properties.has(field) || !validType(args.get(field), properties.get(field)))
                throw new ToolInputException("工具参数与定义不符");
        }
    }

    private static boolean validType(JsonNode value, JsonNode field) {
        return switch (field.path(TYPE).asString("")) {
            case STRING -> value.isString();
            case INTEGER -> value.isIntegralNumber();
            case OBJECT -> value.isObject();
            case ARRAY -> value.isArray() && value.values().stream().allMatch(item -> validType(item, field.path(ITEMS)));
            default -> !value.isNull();
        };
    }
}
