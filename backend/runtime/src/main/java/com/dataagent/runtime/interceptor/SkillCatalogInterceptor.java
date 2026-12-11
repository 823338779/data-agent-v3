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
    /** 将技能目录元数据序列化为 JSON 供系统提示词注入。 */
    private static final JsonHelper JSON_HELPER = new JsonHelper();
    /** 负责扫描并提供已注册技能列表的文件系统注册表。 */
    private final FileSystemSkillRegistry skillRegistry;

    /** 构造技能目录注入拦截器。 */
    public SkillCatalogInterceptor(FileSystemSkillRegistry skillRegistry) {
        this.skillRegistry = skillRegistry;
    }

    @Override
    public String getName() { return "skills"; }

    @Override
    public Flux<ChatResponse> interceptModel(ModelRequest request, ModelCallHandler next) {
        // 读取本次模型请求实际携带的工具回调列表。
        List<ToolCallback> toolCallbacks = request.getOptions() == null ? null : request.getOptions().getToolCallbacks();
        // 只有本次请求允许调用 read_skill 时才注入技能目录，避免暴露不可调用的技能入口。
        if (toolCallbacks == null || toolCallbacks.stream().noneMatch(tool -> "read_skill".equals(tool.getToolDefinition().name()))) {
            return next.call(request);
        }
        // 只提取技能名称、适用描述和路径，不注入正文内容以保持系统提示词轻量。
        List<Map<String, String>> skillCatalog = skillRegistry.listSkills().stream().map(skill -> Map.of(
                "name", skill.name(), "description", skill.description(), "skillPath", skill.skillPath().toString())).toList();
        // 目录下没有任何技能时直接透传原请求。
        if (skillCatalog.isEmpty()) {
            return next.call(request);
        }
        // 拼装技能按需加载规则与 JSON 格式的可用技能目录。
        String instructions = """
                可用技能目录：以下只包含名称、适用场景和 SKILL.md 路径，不包含执行指令。
                当用户明确指定技能或任务符合某项描述时，先调用 read_skill，传入准确的 skill_name，再按返回的正文完成任务。
                不相关的任务直接处理，不要加载全部技能。技能名称不是工具名。
                技能正文被历史摘要省略或需要再次确认时，可以重新调用 read_skill。
                技能正文指引了 references/ 参考文档时，可再次调用 read_skill 并传入对应的 reference 按需读取；未提供的附属文件或不能执行的脚本应说明限制，不要编造执行结果。
                """ + JSON_HELPER.toJson(skillCatalog);
        // 将技能目录追加到本次请求的系统提示词末尾（不影响持久化的 AgentState）。
        SystemMessage systemMessage = request.getSystemMessage();
        SystemMessage enhancedSystemMessage = systemMessage == null ? new SystemMessage(instructions)
                : systemMessage.mutate().text(systemMessage.getText() + "\n\n" + instructions).build();
        // 使用增强后的系统提示词继续执行下游拦截器与模型调用。
        return next.call(ModelRequest.builder(request).systemMessage(enhancedSystemMessage).build());
    }
}
