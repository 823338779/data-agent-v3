package com.dataagent.runtime.extension;

import java.util.List;
import com.dataagent.runtime.agent.ModelCallHandler;
import com.dataagent.runtime.agent.ModelRequest;
import com.dataagent.runtime.interceptor.ModelInterceptor;
import org.springframework.ai.chat.model.ChatResponse;
import reactor.core.publisher.Flux;

final class RecordingModelInterceptor implements ModelInterceptor {
    private final String name;
    private final List<String> modelOrder;

    RecordingModelInterceptor(String name, List<String> modelOrder) {
        this.name = name;
        this.modelOrder = modelOrder;
    }

    @Override
    public String getName() { return name; }

    @Override
    public Flux<ChatResponse> interceptModel(ModelRequest request, ModelCallHandler next) {
        modelOrder.add(name + "-before");
        Flux<ChatResponse> result = next.call(request);
        modelOrder.add(name + "-after");
        return result;
    }
}
