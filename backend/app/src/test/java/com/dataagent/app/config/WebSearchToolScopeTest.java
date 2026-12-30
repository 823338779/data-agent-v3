package com.dataagent.app.config;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.runtime.agent.RunExecution;
import com.dataagent.runtime.hook.AgentHooks;
import com.dataagent.runtime.interceptor.ModelInterceptor;
import com.dataagent.runtime.toolexecutor.ToolExecutor;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.tool.execution.DefaultToolExecutionExceptionProcessor;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import reactor.core.publisher.Flux;
import com.dataagent.model.agent.RunContext;

import static org.junit.jupiter.api.Assertions.*;

class WebSearchToolScopeTest {

    @Test
    void mainAgentOffersWebSearchOnlyWhenEnabled() {
        assertFalse(modelTools(Map.of()).contains("web_search"));
        assertTrue(modelTools(Map.of("app.web-search.enabled", "true",
                "app.web-search.tavily-api-key", "unused-test-key")).contains("web_search"));
    }

    @Test
    void anySearchKeepsTheSameModelToolAndDoesNotRequireATavilyKey() {
        assertEquals(Set.of("web_search"), modelTools(Map.of(
                "WEB_SEARCH_ENABLED", "true",
                "WEB_SEARCH_PROVIDER", "anysearch",
                "ANYSEARCH_API_KEY", "any-test-key")));
    }

    private Set<String> modelTools(Map<String, Object> properties) {
        try (AnnotationConfigApplicationContext spring = new AnnotationConfigApplicationContext()) {
            spring.getEnvironment().getPropertySources().addFirst(new MapPropertySource("test", properties));
            spring.scan("com.dataagent.tool.web");
            spring.refresh();

            Set<String> names = new HashSet<>();
            ModelInterceptor capture = (identity, state, tools, attributes, prompt, next) -> {
                names.addAll(tools.keySet());
                return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("完成")))));
            };
            AgentHooks hooks = new AgentHooks(List.of());
            ToolExecutor executor = new ToolExecutor(new DefaultToolExecutionExceptionProcessor(false), hooks, List.of());
            ReactAgent agent = new ChatConfiguration().mainAgent(Optional.of(prompt -> fail("不调用真实模型")),
                    hooks, List.of(capture), executor, spring.getBeanProvider(AgentTool.class));
            AgentLoopState state = new AgentLoopState(List.of(new SystemMessage(agent.systemPrompt())));
            RunExecution run = new RunExecution(
                    new RunContext(new AccountIdentity(UUID.randomUUID()), "s", "r", Map.of()),
                    event -> {}, null);
            agent.run(run, state, null, com.dataagent.model.agent.ReactRunScope.root());
            return names;
        }
    }
}
