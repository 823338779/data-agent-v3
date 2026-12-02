package dev.reactchat;

import com.alibaba.cloud.ai.graph.agent.hook.skills.SkillsAgentHook;
import com.alibaba.cloud.ai.graph.skills.registry.filesystem.FileSystemSkillRegistry;
import dev.tool.CalculateTool;
import dev.tool.ConvertTimeZoneTool;
import dev.tool.CurrentTimeTool;
import dev.tool.DaysBetweenTool;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.openai.api.OpenAiApi;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.function.FunctionToolCallback;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.nio.file.Path;

/** 统一装配对话模型、Skill Hook 和 Agent 工具。 */
@Configuration(proxyBeanMethods = false)
class AgentConfiguration {
    @Bean
    ChatModel model(@Value("${chat.model.base-url}") String url, @Value("${chat.model.api-key}") String key,
                    @Value("${chat.model.name}") String name) {
        // 模型服务使用 OpenAI Chat Completions 兼容协议。
        OpenAiApi api = OpenAiApi.builder().baseUrl(url).apiKey(key).build();
        return OpenAiChatModel.builder().openAiApi(api)
                .defaultOptions(OpenAiChatOptions.builder().model(name).build()).build();
    }

    @Bean
    SkillsAgentHook skills(@Value("${CHAT_SKILLS_DIR:./skills}") Path directory) {
        // 只向模型公布技能目录，框架通过 read_skill 按需读取正文。
        FileSystemSkillRegistry registry = FileSystemSkillRegistry.builder()
                .projectSkillsDirectory(directory.toAbsolutePath().toString()).build();
        return SkillsAgentHook.builder().skillRegistry(registry).build();
    }

    // 每个工具以独立的 ToolCallback 注册，应用层统一注入这些回调。
    @Bean
    ToolCallback currentTimeTool() {
        return FunctionToolCallback.builder(CurrentTimeTool.NAME, new CurrentTimeTool())
                .description(CurrentTimeTool.DESCRIPTION).inputType(CurrentTimeTool.TimeQuery.class).build();
    }

    @Bean
    ToolCallback convertTimeZoneTool() {
        return FunctionToolCallback.builder(ConvertTimeZoneTool.NAME, new ConvertTimeZoneTool())
                .description(ConvertTimeZoneTool.DESCRIPTION).inputType(ConvertTimeZoneTool.TimeZoneQuery.class).build();
    }

    @Bean
    ToolCallback daysBetweenTool() {
        return FunctionToolCallback.builder(DaysBetweenTool.NAME, new DaysBetweenTool())
                .description(DaysBetweenTool.DESCRIPTION).inputType(DaysBetweenTool.DateRange.class).build();
    }

    @Bean
    ToolCallback calculateTool() {
        return FunctionToolCallback.builder(CalculateTool.NAME, new CalculateTool())
                .description(CalculateTool.DESCRIPTION).inputType(CalculateTool.Calculation.class).build();
    }
}
