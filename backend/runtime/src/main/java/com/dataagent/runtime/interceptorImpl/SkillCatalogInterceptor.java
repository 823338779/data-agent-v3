package com.dataagent.runtime.interceptorImpl;

import com.dataagent.model.account.AccountIdentity;
import com.dataagent.model.agent.AgentLoopState;
import com.dataagent.model.tool.AgentTool;
import com.dataagent.runtime.interceptor.ModelInterceptor;
import com.dataagent.runtime.prompt.AgentPrompt;
import com.dataagent.tool.skills.FileSystemSkillRegistry;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.util.JsonHelper;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Flux;

/** 仅向有权使用 read_skill 的模型请求追加技能目录。 */
@Component
@Order(100)
@RequiredArgsConstructor
public final class SkillCatalogInterceptor implements ModelInterceptor {
    private static final JsonHelper JSON_HELPER = new JsonHelper();
    private final FileSystemSkillRegistry skillRegistry;

    @Override
    public Flux<ChatResponse> interceptModel(AccountIdentity identity, AgentLoopState state, Map<String, AgentTool> tools,
            Map<String, Object> attributes, Prompt prompt, Function<Prompt, Flux<ChatResponse>> next) {
        if (!AgentPrompt.hasTool(prompt, "read_skill")) return next.apply(prompt);
        List<Map<String, String>> skillCatalog = skillRegistry.listSkills().stream().map(skill -> Map.of(
                "name", skill.name(), "description", skill.description(), "skillPath", skill.skillPath().toString())).toList();
        if (skillCatalog.isEmpty()) {
            return next.apply(prompt);
        }
        String instructions = """
                可用技能目录：以下只包含名称、适用场景和 SKILL.md 路径，不包含执行指令。
                当用户明确指定技能或任务符合某项描述时，先调用 read_skill，传入准确的 skill_name，再按返回的正文完成任务。
                不相关的任务直接处理，不要加载全部技能。技能名称不是工具名。
                技能正文被历史摘要省略或需要再次确认时，可以重新调用 read_skill。
                技能正文指引了 references/ 参考文档时，可再次调用 read_skill 并传入对应的 reference 按需读取；未提供的附属文件或不能执行的脚本应说明限制，不要编造执行结果。
                """ + JSON_HELPER.toJson(skillCatalog);
        return next.apply(AgentPrompt.appendInstructions(prompt, instructions));
    }
}
