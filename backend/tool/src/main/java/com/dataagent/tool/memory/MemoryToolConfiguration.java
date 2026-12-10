package com.dataagent.tool.memory;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import com.dataagent.model.account.AccountToolContext;
import org.springframework.ai.chat.model.ToolContext;

import com.dataagent.model.memory.MemoryStore;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 按命名空间和键读取或替换一条跨会话记忆。 */
@Configuration(proxyBeanMethods = false)
class MemoryToolConfiguration {
    record GetMemoryArguments(List<String> namespace, String key) {}
    record SaveMemoryArguments(List<String> namespace, String key, Map<String, Object> value) {}
    record MemoryResponse(String message, Map<String, Object> value) {}

    private static UUID userId(ToolContext context) {
        if (context != null && context.getContext().get(AccountToolContext.TOOL_CONTEXT_KEY) instanceof AccountToolContext account) {
            return account.userId();
        }
        throw new IllegalArgumentException("请从已登录账号的聊天会话调用记忆工具。");
    }

    @Bean
    FunctionToolCallback<GetMemoryArguments, MemoryResponse> getMemory(MemoryStore store) {
        return FunctionToolCallback.<GetMemoryArguments, MemoryResponse>builder("getMemory", (request, context) ->
                        store.findValue(userId(context), request.namespace(), request.key())
                                .map(value -> new MemoryResponse("找到", value))
                                .orElseGet(() -> new MemoryResponse("未找到", Map.of())))
                .description("按 namespace 和 key 获取长期记忆。跨会话偏好默认使用 namespace=[\"users\",\"local-user\",\"memories\"]、key=preferences。")
                .inputType(GetMemoryArguments.class).build();
    }

    @Bean
    FunctionToolCallback<SaveMemoryArguments, MemoryResponse> saveMemory(MemoryStore store) {
        return FunctionToolCallback.<SaveMemoryArguments, MemoryResponse>builder("saveMemory", (request, context) -> {
                    store.put(userId(context), request.namespace(), request.key(), request.value());
                    return new MemoryResponse("已保存", request.value());
                })
                .description("按 namespace 和 key 保存长期记忆。用户要求保存或更正偏好时，先通过 getMemory 读取再写入完整 value。")
                .inputType(SaveMemoryArguments.class).build();
    }
}
