package com.dataagent.runtime.extension;

import com.dataagent.runtime.agent.ModelCallHandler;
import com.dataagent.runtime.agent.ModelRequest;
import java.util.List;
import org.springframework.ai.chat.model.ChatResponse;
import reactor.core.publisher.Flux;

/** 测试用模型调用处理器：按调用顺序记录标签。 */
final class RecordingModelCallHandler implements ModelCallHandler {

    private final String label;
    private final List<String> order;

    RecordingModelCallHandler(String label, List<String> order) {
        this.label = label;
        this.order = order;
    }

    @Override
    public Flux<ChatResponse> call(ModelRequest request) {
        order.add(label);
        return Flux.empty();
    }
}
