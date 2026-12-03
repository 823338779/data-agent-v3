package dev.tool.memory;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.store.Store;
import com.alibaba.cloud.ai.graph.store.StoreItem;
import org.jspecify.annotations.Nullable;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.ai.tool.execution.ToolCallResultConverter;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.ai.tool.metadata.ToolMetadata;
import org.springframework.context.annotation.Bean;
import org.springframework.stereotype.Component;

import java.lang.reflect.Type;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiFunction;

import static com.alibaba.cloud.ai.graph.agent.tools.ToolContextConstants.AGENT_CONFIG_CONTEXT_KEY;

@Component
public class GetLongTermMemory {

    @Bean
    FunctionToolCallback<GetMemoryRequest, MemoryResponse> getMemory() {
        return FunctionToolCallback.builder("getMemory",
                        (BiFunction<GetMemoryRequest, ToolContext, MemoryResponse>) (request, context) -> {
                            RunnableConfig runnableConfig = (RunnableConfig) context.getContext().get(AGENT_CONFIG_CONTEXT_KEY);
                            Store store = runnableConfig.store();
                            Optional<StoreItem> itemOpt = store.getItem(request.namespace(), request.key());
                            return new MemoryResponse(
                                    itemOpt.isPresent() ? "找到" : "未找到",
                                    itemOpt.map(StoreItem::getValue).orElse(Map.of())
                            );
                        })
                .description("从长期记忆获取")
                .inputType(GetMemoryRequest.class)
                .build();
    }
}
