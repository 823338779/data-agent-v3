package com.metricplatform.runtimeimpl.tool.memory;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import com.metricplatform.runtimeimpl.account.AccountToolContext;
import org.springframework.ai.chat.model.ToolContext;

import com.metricplatform.runtimeimpl.persistence.service.MemoryStoreService;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** 按命名空间和键读取或替换一条跨会话记忆。 */
@Configuration(proxyBeanMethods = false)
class MemoryTools {
    record GetMemoryRequest(List<String> namespace, String key) {}
    record SaveMemoryRequest(List<String> namespace, String key, Map<String, Object> value) {}
    record MemoryResponse(String message, Map<String, Object> value) {}

    private static UUID userId(ToolContext context) {
        if (context != null && context.getContext().get(AccountToolContext.KEY) instanceof AccountToolContext account) {
            return account.userId();
        }
        throw new IllegalArgumentException("请从已登录账号的聊天会话调用记忆工具。");
    }

    @Bean
    FunctionToolCallback<GetMemoryRequest, MemoryResponse> getMemory(MemoryStoreService store) {
        return FunctionToolCallback.<GetMemoryRequest, MemoryResponse>builder("getMemory", (request, context) ->
                        store.find(userId(context), request.namespace(), request.key())
                                .map(item -> new MemoryResponse("找到", item.getValue()))
                                .orElseGet(() -> new MemoryResponse("未找到", Map.of())))
                .description("按 namespace 和 key 获取长期记忆。")
                .inputType(GetMemoryRequest.class).build();
    }

    @Bean
    FunctionToolCallback<SaveMemoryRequest, MemoryResponse> saveMemory(MemoryStoreService store) {
        return FunctionToolCallback.<SaveMemoryRequest, MemoryResponse>builder("saveMemory", (request, context) -> {
                    store.put(userId(context), request.namespace(), request.key(), request.value());
                    return new MemoryResponse("已保存", request.value());
                })
                .description("按 namespace 和 key 保存长期记忆；value 会替换该键的完整内容。")
                .inputType(SaveMemoryRequest.class).build();
    }
}
