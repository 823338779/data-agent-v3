package com.datagent.tool;

import static org.assertj.core.api.Assertions.*;
import java.time.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.ai.tool.method.MethodToolCallback;
import org.springframework.ai.tool.resolution.StaticToolCallbackResolver;
import tools.jackson.databind.json.JsonMapper;
import com.datagent.persistence.SessionMessage;
import org.springframework.ai.chat.messages.part.ToolResultPart;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import com.datagent.persistence.SessionMessage.ToolCall;
import com.datagent.tool.asset.AssetSearchCursors;
import com.datagent.tool.asset.PlatformAssetClient;
import com.datagent.tool.asset.PlatformAssetTool;
import com.datagent.tool.git.EditModelFilesTool;
import static org.mockito.Mockito.mock;

class NativeToolTest {
    /** 直接执行框架回调，使用与运行时相同的 JSON 回执格式。 */
    private final JsonMapper json = new JsonMapper();
    private final Clock clock = Clock.fixed(Instant.parse("2026-11-26T01:00:00Z"), ZoneOffset.UTC);
    private final ToolCallback time = ToolCallbacks.from(new CurrentTimeTool(clock))[0];
    private final ToolCallback zone = ToolCallbacks.from(new ConvertTimezoneTool())[0];

    @Test void usesFixedClockAndConvertsTheSameInstant() {
        AtomicInteger starts = new AtomicInteger();
        SessionMessage now = invoke(time, new ToolCall("a", "current_time", "{}"), null, List.of(), starts::incrementAndGet);
        assertThat(now.content()).contains("2026-11-26T01:00:00Z");
        SessionMessage tokyo = invoke(zone, new ToolCall("b", "convert_timezone",
                "{\"timestamp\":\"2026-11-26T01:00:00Z\",\"timezone\":\"Asia/Tokyo\"}"), null, List.of(), starts::incrementAndGet);
        assertThat(tokyo.content()).contains("2026-11-26T10:00:00+09:00");
        assertThat(starts.get()).isEqualTo(2);
    }

    @Test void invalidCallsNeverStart() {
        var restricted = new StaticToolCallbackResolver(List.of(zone));
        List<ToolCall> invalid = List.of(new ToolCall("b", "convert_timezone", "{\"timestamp\":\"2026-11-26T01:00:00\",\"timezone\":\"UTC\"}"),
                new ToolCall("c", "convert_timezone", "{\"timestamp\":\"2026-11-26T01:00:00Z\",\"timezone\":\"Mars\"}"),
                new ToolCall("d", "convert_timezone", "[]"));
        for (ToolCall call : invalid) {
            SessionMessage result = invoke(restricted.resolve(call.name()), call, null, List.of(), () -> fail("invalid call started"));
            assertThat(result.success()).isFalse();
            assertThat(result.toolCallId()).isEqualTo(call.id());
        }
        assertThat(restricted.resolve(CurrentTimeTool.NAME)).isNull();
    }

    @Test void modelingArgumentErrorsShowStructuredReplacementExample() {
        ToolCallback editor = new EditModelFilesTool().callback();
        for (String args : List.of("{\"expectedSha\":\"v\",\"changes\":\"[]\"}", "{\"expected_sha\":\"v\",\"changes\":[]}")) {
            SessionMessage error = invoke(editor, new ToolCall(PROBE, EditModelFilesTool.NAME, args),
                    new EditModelFilesTool.Scope(null, PROBE, 0, null), List.of(), () -> fail("编辑不应开始"));
            assertThat(error.success()).isFalse();
            assertThat(new JsonMapper().readTree(error.content()).path("error").asString())
                    .contains("\"expectedSha\"", "\"changes\":[{", "\"oldText\"");
        }
    }

    @Test void rejectsDuplicateNamesAtStartup() {
        assertThatThrownBy(() -> ToolCallbacks.from(new CurrentTimeTool(clock), new CurrentTimeTool(clock)))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void memorySchemaKeepsActionRequiredAndItsOperationFieldsOptional() {
        // 框架根据带注解的方法生成参数说明，执行上下文只由服务端传入。
        var definition = ToolCallbacks.from(new MemoryTool())[0].getToolDefinition();
        var schema = json.readTree(definition.inputSchema());
        assertThat(definition.name()).isEqualTo(MemoryTool.NAME);
        assertThat(schema.path("properties").propertyNames())
                .containsExactlyInAnyOrder(MemoryTool.ACTION, MemoryTool.CONTENT, MemoryTool.OLD, MemoryTool.NEW);
        assertThat(schema.path("required").size()).isOne();
        assertThat(schema.path("required").path(0).asString()).isEqualTo(MemoryTool.ACTION);
    }

    @Test void validatesStringArrayArguments() {
        // 泛型签名为框架提供数组元素的类型，执行前按该类型校验输入。
        Object list = new Object() {
            @Tool(name = PROBE, description = PROBE, resultConverter = ToolInvocation.ReceiptConverter.class)
            public ToolResultPart probe(@ToolParam(description = PROBE) List<String> metrics, ToolContext context) {
                ToolInvocation call = ToolInvocation.from(context);
                call.started();
                return call.request().resultPart(metrics.getFirst(), true);
            }
        };
        ToolCallback callback = ToolCallbacks.from(list)[0];
        assertThat(invoke(callback, new ToolCall(PROBE, PROBE, "{\"metrics\":[\"sales\"]}"), null, List.of(), () -> {}).success()).isTrue();
        for (String args : List.of("{\"metrics\":[\"sales\",123]}", "{\"metrics\":null}", "{\"metrics\":\"sales\"}",
                "{\"metrics\":[\"sales\"],\"environmentId\":\"override\"}")) {
            assertThat(invoke(callback, new ToolCall(PROBE, PROBE, args), null, List.of(), () -> fail("无效参数不应开始")).success()).isFalse();
        }
    }

    @Test void discoversAndDispatchesAnnotatedMethodsWithEachInvocationsScope() {
        // 框架从注解发现工具，每次调用都使用自己的作用域和消息。
        Object scope = new Object();
        Object scoped = new Object() {
            @Tool(name = PROBE, description = PROBE, resultConverter = ToolInvocation.ReceiptConverter.class)
            public ToolResultPart probe(ToolContext context) {
                ToolInvocation call = ToolInvocation.from(context);
                if (call.scope() != scope || call.messages().isEmpty()) {
                    throw new SecurityException("调用缺少运行信息");
                }
                call.started();
                return call.request().resultPart(PROBE, true);
            }
        };
        ToolCallback[] discovered = ToolCallbacks.from(new CurrentTimeTool(clock), new ConvertTimezoneTool(), scoped);
        ToolCallback callback = new StaticToolCallbackResolver(List.of(discovered)).resolve(PROBE);
        List<Message> messages = List.of(new UserMessage(PROBE));
        ToolCall call = new ToolCall(PROBE, PROBE, EMPTY_ARGS);
        AtomicInteger starts = new AtomicInteger();
        assertThat(discovered).extracting(tool -> tool.getToolDefinition().name())
                .containsExactly(CurrentTimeTool.NAME, ConvertTimezoneTool.NAME, PROBE);
        assertThat(invoke(callback, call, scope, List.of(), starts::incrementAndGet).success()).isFalse();
        assertThat(invoke(callback, call, null, messages, starts::incrementAndGet).success()).isFalse();
        SessionMessage result = invoke(callback, call, scope, messages, starts::incrementAndGet);
        assertThat(result.content()).isEqualTo(PROBE);
        assertThat(starts.get()).isOne();
        assertThatThrownBy(() -> ToolCallbacks.from(scoped, scoped))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test void nativeCallbackRunsItsBoundToolAndPreservesTheOriginalCallAndReceipt() {
        // 原生回调的返回值包含完整业务回执，保留框架提供的调用 ID。
        assertThat(time).isInstanceOf(MethodToolCallback.class);
        ToolCall request = new ToolCall(PROBE, CurrentTimeTool.NAME, EMPTY_ARGS);
        AtomicInteger starts = new AtomicInteger();
        ToolInvocation invocation = new ToolInvocation(request, null, List.of(), json, starts::incrementAndGet);
        ToolResultPart part = new CurrentTimeTool(clock).currentTime(
                new ToolInvocation(request, null, List.of(), json, () -> {}).context());
        assertThat(part.id()).isEqualTo(request.id());
        assertThat(part.name()).isEqualTo(request.name());
        assertThat(part.isError()).isFalse();
        SessionMessage receipt = json.readValue(time.call(EMPTY_ARGS, invocation.context()), SessionMessage.class);
        assertThat(receipt).isEqualTo(SessionMessage.result(part));
        assertThat(receipt.content()).contains(clock.instant().toString());
        assertThat(receipt.success()).isTrue();
        assertThat(receipt.toolCallId()).isEqualTo(request.id());
        assertThat(starts.get()).isOne();

        // 校验失败也向调用图返回带原始 ID 的失败回执。
        SessionMessage invalid = invoke(time, new ToolCall(PROBE, CurrentTimeTool.NAME, INVALID_ARGS), null, List.of(), starts::incrementAndGet);
        assertThat(invalid.success()).isFalse();
        assertThat(invalid.toolCallId()).isEqualTo(request.id());
        assertThat(starts.get()).isOne();
    }

    @Test void frameworkCannotResolveAnOperationFromTheOtherSessionMode() {
        // 即使模型返回另一种会话的已知工具名，框架也拿不到对应的执行回调。
        EditModelFilesTool edit = new EditModelFilesTool();
        PlatformAssetTool assets = new PlatformAssetTool(mock(PlatformAssetClient.class), mock(AssetSearchCursors.class),
                PlatformAssetTool.Kind.ASSETS);
        var environment = new StaticToolCallbackResolver(List.of(assets.callback()));
        var modeling = new StaticToolCallbackResolver(List.of(edit.callback()));
        assertThat(environment.resolve(EditModelFilesTool.NAME)).isNull();
        assertThat(modeling.resolve(assets.name())).isNull();
        assertThat(environment.resolve(assets.name())).isNotNull();
        assertThat(modeling.resolve(EditModelFilesTool.NAME)).isNotNull();
    }

    private SessionMessage invoke(ToolCallback callback, ToolCall request, Object scope, List<Message> messages, Runnable onStart) {
        ToolInvocation invocation = new ToolInvocation(request, scope, messages, json, onStart);
        return invocation.execute(callback.getToolDefinition(),
                ctx -> callback.call(request.arguments(), ctx.context()));
    }

    private static final String PROBE = "context_probe", EMPTY_ARGS = "{}", INVALID_ARGS = "[]";
}
