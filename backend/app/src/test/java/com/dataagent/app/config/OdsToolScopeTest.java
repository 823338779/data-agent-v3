package com.dataagent.app.config;

import static org.junit.jupiter.api.Assertions.*;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.agent.RunContext;
import com.dataagent.model.ods.*;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.runtime.agent.RunExecution;
import com.dataagent.runtime.hook.AgentHooks;
import com.dataagent.runtime.interceptor.ModelInterceptor;
import com.dataagent.runtime.interceptorImpl.OdsContextInterceptor;
import com.dataagent.runtime.toolexecutor.ToolExecutor;
import com.dataagent.tool.chat.AskUserTool;
import com.dataagent.tool.knowledge.SearchKnowledgeTool;
import com.dataagent.tool.ods.OdsSourceResolver;
import java.sql.Connection;
import java.util.*;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.execution.DefaultToolExecutionExceptionProcessor;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import reactor.core.publisher.Flux;

class OdsToolScopeTest implements OdsSourceResolver {
    private final List<String> prompts = new ArrayList<>();
    private final List<OdsBinding> bindings = new ArrayList<>();
    private final List<Set<String>> toolSets = new ArrayList<>();

    @Override public Connection open(UUID user, OdsSelection selection) {
        return fail("模型请求不应解密凭证");
    }

    @Override public boolean current(UUID user, OdsSelection selection) {
        return fail();
    }

    @Test void keepsDatabaseConfigurationInToolContextAcrossRunsAndWorkflowNodes() {
        try (AnnotationConfigApplicationContext spring = context()) {
            ReactAgent agent = agent(spring);
            run(agent, "ods_a");
            run(agent, "ods_b");
            run(agent.forNode("developer"), "ods_a");
            assertEquals(List.of("ods_a", "ods_b", "ods_a"), bindings.stream().map(OdsBinding::schema).toList());
            assertEquals("仅工具可见", bindings.get(0).name());
            assertEquals(1, new HashSet<>(prompts).size());
            for (String value : List.of("ods_a", "ods_b", "仅工具可见", "sample-secret")) {
                assertFalse(prompts.toString().contains(value), value);
            }
        }
    }

    @Test void prefersSelectedOdsForTableListsEvenWithAnExistingSystemPrompt() {
        try (AnnotationConfigApplicationContext spring = context()) {
            ReactAgent agent = agent(spring);
            run(agent, "ecommerce_dw");
            run(agent, null);
            String selected = prompts.get(0);
            assertTrue(agent.systemPrompt().contains("上游数据源") && agent.systemPrompt().contains("原始业务表"));
            assertTrue(selected.contains("上游数据源") && selected.contains("原始业务表"));
            assertTrue(selected.contains("当前仓库中有哪些表"));
            assertTrue(selected.contains("优先调用 ods_query") && selected.contains("SHOW TABLES"));
            assertTrue(selected.contains("不询问分支"));
            assertTrue(selected.contains("dbt") && selected.contains("Git"));
            assertFalse(prompts.get(1).contains("SHOW TABLES"));
            assertTrue(prompts.get(1).contains("未选择上游数据源"));
        }
    }

    @Test void keepsExistingTools() {
        try (AnnotationConfigApplicationContext spring = context()) {
            ReactAgent agent = agent(spring);
            run(agent, null);
            for (String node : List.of("spec-analyst", "planner", "developer")) run(agent.forNode(node), "ods_a");
            for (Set<String> names : toolSets) {
                assertTrue(names.contains("ods_query"));
                assertFalse(names.contains("ods_list_tables"));
                assertFalse(names.contains("ods_describe_table"));
                assertFalse(names.contains("ods_query_sql"));
            }
            run(agent.forNodeWithTools("knowledge", Set.of("ask_user", "search_knowledge")), "ods_b");
            assertEquals(Set.of("ask_user", "search_knowledge"), toolSets.get(4));
            assertFalse(prompts.get(4).contains("ods_b"));
        }
    }

    private AnnotationConfigApplicationContext context() {
        AnnotationConfigApplicationContext spring = new AnnotationConfigApplicationContext();
        spring.registerBean(OdsSourceResolver.class, () -> this);
        spring.registerBean(SearchKnowledgeTool.class, () -> new SearchKnowledgeTool((id, q, kb, n) -> fail(), 5));
        spring.scan("com.dataagent.tool.ods");
        spring.register(AskUserTool.class);
        spring.refresh();
        return spring;
    }

    private ReactAgent agent(AnnotationConfigApplicationContext spring) {
        ModelInterceptor capture = (id, state, tools, attrs, prompt, next) -> {
            prompts.add(prompt.getInstructions().get(0).getText());
            ToolCallingChatOptions options = (ToolCallingChatOptions) prompt.getOptions();
            bindings.add((OdsBinding) options.getToolContext().get(OdsBinding.CONTEXT_KEY));
            toolSets.add(tools.keySet());
            return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("完成")))));
        };
        AgentHooks hooks = new AgentHooks(List.of());
        ToolExecutor executor = new ToolExecutor(new DefaultToolExecutionExceptionProcessor(false), hooks, List.of());
        return new ChatConfiguration().mainAgent(Optional.of(prompt -> fail()), hooks,
                List.of(new OdsContextInterceptor(), capture), executor, spring.getBeanProvider(AgentTool.class));
    }

    private void run(ReactAgent agent, String schema) {
        Map<String, Object> values = new HashMap<>();
        values.put("private", "sample-secret");
        if (schema != null) values.put(OdsBinding.CONTEXT_KEY, new OdsBinding(UUID.randomUUID(), 1L, "仅工具可见", schema, false));
        RunExecution run = new RunExecution(
                new RunContext(new AccountIdentity(UUID.randomUUID()), "s", UUID.randomUUID().toString(), values),
                null, event -> {}, null);
        agent.run(run, new AgentLoopState(List.of(new SystemMessage("规则"))), null, null);
    }
}
