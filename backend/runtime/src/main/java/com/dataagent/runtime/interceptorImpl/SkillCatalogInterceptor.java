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
        String instructions = "可用技能目录（包含名称、简介和 SKILL.md 路径）：\n" + JSON_HELPER.toJson(skillCatalog);
        return next.apply(AgentPrompt.appendInstructions(prompt, instructions));
    }
}
