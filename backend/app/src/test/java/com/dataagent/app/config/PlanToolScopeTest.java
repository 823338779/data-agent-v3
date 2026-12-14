package com.dataagent.app.config;

import com.dataagent.app.workflow.DbtModelingWorkflow;
import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentState;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.runtime.agent.ReactAgent;
import com.dataagent.runtime.agent.RunExecution;
import com.dataagent.runtime.hook.AgentHooks;
import com.dataagent.runtime.interceptor.ModelInterceptor;
import com.dataagent.runtime.toolexecutor.ToolExecutor;
import com.dataagent.tool.workflow.StartWorkflowTool;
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
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import reactor.core.publisher.Flux;

import static org.junit.jupiter.api.Assertions.*;

class PlanToolScopeTest {
    @Test
    void registersOnlyPublicWorkflowNames() {
        ChatConfiguration config = new ChatConfiguration();
        StartWorkflowTool start = config.startWorkflowTool(List.of(new DbtModelingWorkflow(null, null, null)));
        String publicSchema = start.getToolDefinition().inputSchema();
        assertTrue(publicSchema.contains("dbt-modeling"));
        assertFalse(publicSchema.contains("agent-knowledge-analyst"));

        DefaultListableBeanFactory beans = new DefaultListableBeanFactory();
        beans.registerSingleton("write", config.writeTodosTool());
        beans.registerSingleton("delegate", config.delegateAgentTool());
        beans.registerSingleton("start", start);
        AgentHooks hooks = new AgentHooks(List.of());
        ToolExecutor executor = new ToolExecutor(new DefaultToolExecutionExceptionProcessor(false), hooks, List.of());
        Set<String> rootNames = new HashSet<>();
        ModelInterceptor capture = (identity, state, tools, attributes, prompt, next) -> {
            rootNames.addAll(tools.keySet());
            return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("完成")))));
        };
        ReactAgent root = config.chatAgent(Optional.of(prompt -> fail("外部调用")), hooks, List.of(capture), executor,
                beans.getBeanProvider(AgentTool.class));
        assertTrue(root.systemPrompt().contains("普通对话中的 git_commit 只用于用户明确要求提交的当前草稿，不能代替工作流审阅"));
        AgentState state = new AgentState(List.of(new SystemMessage(root.systemPrompt())));
        RunExecution run = new RunExecution(new AccountIdentity(UUID.randomUUID()), "s", "run", Map.of(),
                event -> {}, null, state, null);
        root.run(run, state, null, null);
        assertTrue(rootNames.contains("write_todos"));
        assertTrue(rootNames.contains("startWorkFlow"));
        assertFalse(rootNames.contains("delegate_agent"));
    }
}
