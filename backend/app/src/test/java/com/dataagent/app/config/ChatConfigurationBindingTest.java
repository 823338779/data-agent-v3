package com.dataagent.app.config;

import com.dataagent.app.workflow.DataExplorationWorkflow;
import com.dataagent.app.workflow.DbtModelingWorkflow;
import com.dataagent.app.workflow.InMemoryGitChangeSetRepository;
import com.dataagent.app.workflow.RepoExplorationWorkflow;
import com.dataagent.model.config.ModelApiProtocol;
import com.dataagent.model.config.ChatProperties;
import com.dataagent.model.git.GitChangeSetRepository;
import com.dataagent.runtime.workflow.AbstractWorkflowDefinition;
import com.dataagent.tool.git.helpers.GitChangeSetService;
import com.dataagent.tool.git.GitCommitTool;
import com.dataagent.tool.git.GitDiffTool;
import com.dataagent.tool.git.helpers.GiteaClient;
import com.dataagent.tool.workflow.StartWorkflowTool;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import static org.junit.jupiter.api.Assertions.*;

class ChatConfigurationBindingTest {
    @Test void workflowComponentScanAutoRegistersAllBuiltInWorkflowsAndRejectsDuplicateNames() {
        ChatConfiguration configuration = new ChatConfiguration();
        try (AnnotationConfigApplicationContext spring = new AnnotationConfigApplicationContext()) {
            GitChangeSetRepository repository = new InMemoryGitChangeSetRepository();
            GitChangeSetService changeSets = new GitChangeSetService(repository, new GiteaClient("http://127.0.0.1:1/api/v1"));
            spring.registerBean(GitChangeSetRepository.class, () -> repository);
            spring.registerBean(GitDiffTool.class, () -> new GitDiffTool(changeSets));
            spring.registerBean(GitCommitTool.class, () -> new GitCommitTool(changeSets));
            spring.scan("com.dataagent.app.workflow");
            spring.refresh();

            List<AbstractWorkflowDefinition> discovered = List.copyOf(
                    spring.getBeansOfType(AbstractWorkflowDefinition.class).values());
            StartWorkflowTool tool = configuration.startWorkflowTool(discovered);
            JsonNode enumNode = JsonMapper.shared().readTree(tool.getToolDefinition().inputSchema())
                    .at("/properties/workflow/enum");
            assertEquals(JsonMapper.shared().readTree("[\"data-explorer\",\"dbt-modeling\",\"repo-explorer\"]"), enumNode);
        }

        assertThrows(IllegalArgumentException.class, () -> configuration.startWorkflowTool(
                List.of(new RepoExplorationWorkflow(), new RepoExplorationWorkflow())));
        assertEquals(List.of(DataExplorationWorkflow.NAME, DbtModelingWorkflow.NAME, RepoExplorationWorkflow.NAME),
                List.of("data-explorer", "dbt-modeling", "repo-explorer"));
    }
    @Test void nestedProviderAndSummaryKeepOriginalBindingKeys() {
        Map<String, String> values = Map.ofEntries(
                Map.entry("app.chat.provider", "openrouter"),
                Map.entry("app.chat.model", "chat-override"),
                Map.entry("app.chat.reasoning-effort", "high"),
                Map.entry("app.chat.providers.openrouter.protocol", "chat-completions"),
                Map.entry("app.chat.providers.openrouter.base-url", "https://model.example/v1"),
                Map.entry("app.chat.providers.openrouter.api-key", "test-key"),
                Map.entry("app.chat.providers.openrouter.model", "provider-default"),
                Map.entry("app.chat.summary.provider", "openrouter"),
                Map.entry("app.chat.summary.model", "summary-model"),
                Map.entry("app.chat.summary.reasoning-effort", "low"),
                Map.entry("app.chat.summary.max-tokens", "4096"));
        ChatProperties properties = new Binder(new MapConfigurationPropertySource(values))
                .bind("app.chat", ChatProperties.class).orElseThrow(() -> new AssertionError("binding missing"));
        assertEquals("chat-override", properties.chatEndpoint().model());
        OpenAiChatOptions options = (OpenAiChatOptions) new ChatConfiguration().chatModel(properties).getOptions();
        assertEquals("high", options.getReasoningEffort());
        assertEquals("provider-default", properties.getProviders().get("openrouter").model());
        assertEquals("summary-model", properties.summaryEndpoint().model());
        assertEquals("low", properties.getSummary().getReasoningEffort());
        assertEquals(4096, properties.getSummary().getMaxTokens());
        assertEquals(ModelApiProtocol.CHAT_COMPLETIONS, properties.chatEndpoint().protocol());
    }
}
