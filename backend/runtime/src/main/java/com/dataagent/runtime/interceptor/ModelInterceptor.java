package com.dataagent.runtime.interceptor;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.tool.AgentTool;
import java.util.Map;
import java.util.function.Function;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

/** 环绕一次推理。调用 next.apply(prompt) 放行，也可替换请求或直接返回响应流。 */
@FunctionalInterface
public interface ModelInterceptor {
    Flux<ChatResponse> interceptModel(AccountIdentity identity, AgentLoopState state, Map<String, AgentTool> tools,
            Map<String, Object> attributes, Prompt prompt, Function<Prompt, Flux<ChatResponse>> next);
}
