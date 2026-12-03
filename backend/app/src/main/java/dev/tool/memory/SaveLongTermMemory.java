package dev.tool.memory;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.store.Store;
import com.alibaba.cloud.ai.graph.store.StoreItem;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.stereotype.Component;

import java.util.function.BiFunction;

import static com.alibaba.cloud.ai.graph.agent.tools.ToolContextConstants.AGENT_CONFIG_CONTEXT_KEY;

@Component
public class SaveLongTermMemory {

    @Bean
    FunctionToolCallback<SaveMemoryRequest, MemoryResponse> saveMemory() {
        return FunctionToolCallback.builder("saveMemory",
                        (BiFunction<SaveMemoryRequest, ToolContext, MemoryResponse>) (request, context) -> {
                            StoreItem item = StoreItem.of(request.namespace(), request.key(), request.value());
                            RunnableConfig runnableConfig = (RunnableConfig) context.getContext().get(AGENT_CONFIG_CONTEXT_KEY);
                            Store store = runnableConfig.store();
                            store.putItem(item);
                            return new MemoryResponse("已保存", request.value());
                        })
                .description("保存到长期记忆")
                .inputType(SaveMemoryRequest.class)
                .build();
    }
}
