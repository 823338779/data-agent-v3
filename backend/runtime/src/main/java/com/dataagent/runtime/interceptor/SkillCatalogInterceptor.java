package com.dataagent.runtime.interceptor;

import java.util.List;
import java.util.Map;

import com.dataagent.runtime.agent.ModelCallHandler;
import com.dataagent.runtime.agent.ModelRequest;
import com.dataagent.tool.skills.FileSystemSkillRegistry;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.util.JsonHelper;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

/** 每次模型请求都从注册表获取技能目录，仅增强该请求的系统指令。 */
@Component
public final class SkillCatalogInterceptor implements ModelInterceptor {
    private static final JsonHelper JSON_HELPER = new JsonHelper();
    private final FileSystemSkillRegistry skillRegistry;

    public SkillCatalogInterceptor(FileSystemSkillRegistry skillRegistry) {
        this.skillRegistry = skillRegistry;
    }

    @Override
    public String getName() { return "skills"; }

    @Override
    public Flux<ChatResponse> interceptModel(ModelRequest request, ModelCallHandler next) {
        List<ToolCallback> toolCallbacks = request.getOptions() == null ? null : request.getOptions().getToolCallbacks();
        if (toolCallbacks == null || toolCallbacks.stream().noneMatch(tool -> "read_skill".equals(tool.getToolDefinition().name()))) {
            return next.call(request);
        }
        List<Map<String, String>> skillCatalog = skillRegistry.listSkills().stream().map(skill -> Map.of(
                "name", skill.name(), "description", skill.description(), "skillPath", skill.skillPath().toString())).toList();
        if (skillCatalog.isEmpty()) {
            return next.call(request);
        }
        String instructions = """
                可用技能目录：以下只包含名称、适用场景和 SKILL.md 路径，不包含执行指令。
                当用户明确指定技能或任务符合某项描述时，先调用 read_skill，传入准确的 skill_name，再按返回的正文完成任务。
                不相关的任务直接处理，不要加载全部技能。技能名称不是工具名。
                技能正文被历史摘要省略或需要再次确认时，可以重新调用 read_skill。
                技能正文指引了 references/ 参考文档时，可再次调用 read_skill 并传入对应的 reference 按需读取；未提供的附属文件或不能执行的脚本应说明限制，不要编造执行结果。
                """ + JSON_HELPER.toJson(skillCatalog);
        SystemMessage systemMessage = request.getSystemMessage();
        SystemMessage enhancedSystemMessage = systemMessage == null ? new SystemMessage(instructions)
                : systemMessage.mutate().text(systemMessage.getText() + "\n\n" + instructions).build();
        return next.call(ModelRequest.builder(request).systemMessage(enhancedSystemMessage).build());
    }
}
