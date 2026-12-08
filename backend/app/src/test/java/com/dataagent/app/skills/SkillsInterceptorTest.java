package com.dataagent.app.skills;

import com.dataagent.runtime.interceptor.SkillsInterceptor;
import com.dataagent.tool.skills.FileSystemSkillRegistry;
import com.dataagent.tool.skills.SkillMetadata;
import com.dataagent.tool.skills.ReadSkillTool;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import com.dataagent.runtime.agent.ModelRequest;
import com.dataagent.runtime.agent.ModelResponse;
import org.springframework.ai.chat.messages.AssistantMessage;
import com.dataagent.runtime.helper.SummarizationHelper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SkillsInterceptorTest {
    @Test
    void readsTheRegistryOnEveryRequestAndLeavesOriginalMessagesAndOptionsUntouched() {
        FileSystemSkillRegistry registry = mock(FileSystemSkillRegistry.class);
        SkillsInterceptor interceptor = new SkillsInterceptor(registry);
        verifyNoInteractions(registry);
        when(registry.listSkills()).thenReturn(List.of(skill("first")), List.of(skill("second")), List.of());
        SystemMessage system = SystemMessage.builder().text("原始规则").metadata(Map.of("owner", "app")).build();
        UserMessage question = new UserMessage("当前问题");
        ToolCallingChatOptions options = ToolCallingChatOptions.builder()
                .toolCallbacks(new ReadSkillTool(registry)).toolContext("sessionId", "session").build();
        Prompt original = new Prompt(List.of(system, question), options);

        Prompt first = intercept(interceptor, original);
        Prompt second = intercept(interceptor, original);
        Prompt empty = intercept(interceptor, original);

        verify(registry, times(3)).listSkills();
        assertThat(first.getInstructions().get(0).getText()).startsWith("原始规则\n\n").contains("first").doesNotContain("second");
        assertThat(second.getInstructions().get(0).getText()).contains("second").doesNotContain("first");
        assertThat(first.getInstructions().get(0).getMetadata()).containsEntry("owner", "app").doesNotContainKey("skillCatalog");
        assertThat(first.getInstructions()).hasSize(2);
        assertThat(first.getInstructions().get(1)).isSameAs(question);
        assertThat(first.getOptions()).isSameAs(options);
        assertThat(original.getInstructions()).containsExactly(system, question);
        assertThat(system.getText()).isEqualTo("原始规则");
        assertThat(empty.getInstructions()).containsExactlyElementsOf(original.getInstructions());
    }

    @Test
    void scopedAgentWithoutReaderKeepsItsStageInstructions() {
        FileSystemSkillRegistry registry = mock(FileSystemSkillRegistry.class);
        when(registry.listSkills()).thenReturn(List.of(skill("dbt")));
        SystemMessage stage = new SystemMessage("核实日期口径");
        Prompt original = new Prompt(List.of(stage), ToolCallingChatOptions.builder().build());
        assertThat(intercept(new SkillsInterceptor(registry), original).getSystemMessage()).isSameAs(stage);
    }

    @Test
    void addsARequestSystemMessageWhenTheConversationHasOnlyASummary() {
        FileSystemSkillRegistry registry = mock(FileSystemSkillRegistry.class);
        when(registry.listSkills()).thenReturn(List.of(skill("review")));
        SystemMessage summary = SummarizationHelper.summaryMessage("旧任务已完成");
        UserMessage question = new UserMessage("新问题");
        Prompt original = new Prompt(List.of(summary, question),
                ToolCallingChatOptions.builder().toolCallbacks(new ReadSkillTool(registry)).build());

        Prompt request = intercept(new SkillsInterceptor(registry), original);

        assertThat(request.getInstructions()).hasSize(3);
        assertThat(request.getInstructions().get(0).getText()).contains("review", "read_skill");
        assertThat(request.getInstructions().subList(1, 3)).containsExactly(summary, question);
        assertThat(summary.getText()).isEqualTo("历史摘要\n旧任务已完成");
        assertThat(original.getInstructions()).containsExactly(summary, question);
    }

    @Test
    void preservesTheSummaryWhenItPrecedesTheActualSystemInstructions() {
        FileSystemSkillRegistry registry = mock(FileSystemSkillRegistry.class);
        when(registry.listSkills()).thenReturn(List.of(skill("review")));
        SystemMessage summary = SummarizationHelper.summaryMessage("历史事实");
        SystemMessage system = new SystemMessage("系统规则");
        Prompt original = new Prompt(List.of(summary, system, new UserMessage("问题")),
                ToolCallingChatOptions.builder().toolCallbacks(new ReadSkillTool(registry)).build());

        Prompt request = intercept(new SkillsInterceptor(registry), original);

        assertThat(request.getInstructions().get(1)).isSameAs(summary);
        assertThat(request.getInstructions().get(0).getText()).startsWith("系统规则\n\n").contains("review");
        assertThat(system.getText()).isEqualTo("系统规则");
    }

    private static SkillMetadata skill(String name) {
        return new SkillMetadata(name, "任务说明", Path.of(name, "SKILL.md"));
    }

    private static Prompt intercept(SkillsInterceptor interceptor, Prompt prompt) {
        AtomicReference<ModelRequest> captured = new AtomicReference<>();
        ModelResponse response = ModelResponse.of(new AssistantMessage("answer"));
        assertThat(interceptor.interceptModel(ModelRequest.fromPrompt(prompt, Map.of()), request -> {
            captured.set(request);
            return response;
        })).isSameAs(response);
        return captured.get().toPrompt();
    }
}
