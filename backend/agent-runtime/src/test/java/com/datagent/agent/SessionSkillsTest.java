package com.datagent.agent;

import com.alibaba.cloud.ai.graph.agent.hook.skills.SkillsAgentHook;
import com.alibaba.cloud.ai.graph.skills.registry.SkillRegistry;
import com.datagent.persistence.SessionStore;
import java.io.IOException;
import java.util.List;
import org.springframework.core.io.ClassPathResource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class SessionSkillsTest {
    private static final String ASSET = "asset-discovery", MODELING = "dbt-modeling", MEMORY = "memory-organization";
    private static final String SUMMARY = "session-summarize", CLASSIFY = "storage-classify";
    private static final String ASSET_INSTRUCTION = "search_assets";

    private static final String MODEL = "fixture", PROMPT = "prompts/general-system.md";
    /** 每次测试独享 Agent 的技能资源。 */
    private final AgentDefinition agent;

    SessionSkillsTest() throws IOException {
        agent = new AgentDefinition(MODEL, new ClassPathResource(PROMPT), List.of(), List.of());
    }

    @AfterEach
    void cleanSkillResources() throws IOException {
        agent.removeSkillFiles();
    }

    @Test
    void eachRunLoadsItsModeAndKeepsIndependentDisabledSkills() throws IOException {
        // 两种模式各自看见四个技能，正文由框架按名称或目录读取。
        SkillsAgentHook qa = agent.skills(SessionStore.QA);
        SkillsAgentHook modeling = agent.skills(SessionStore.MODELING);
        assertThat(qa.listSkills()).extracting(skill -> skill.getName())
                .containsExactlyInAnyOrder(ASSET, MEMORY, SUMMARY, CLASSIFY);
        assertThat(modeling.listSkills()).extracting(skill -> skill.getName())
                .containsExactlyInAnyOrder(MODELING, MEMORY, SUMMARY, CLASSIFY);
        SkillRegistry registry = qa.getSkillRegistry();
        String assetPath = registry.get(ASSET).orElseThrow().getSkillPath();
        assertThat(registry.readSkillContentByPath(assetPath)).contains(ASSET_INSTRUCTION)
                .isEqualTo(registry.readSkillContent(ASSET));

        // 当前问答禁用技能后，已创建的建模运行和下一次问答仍能加载它。
        assertThat(registry.disable(MEMORY)).isTrue();
        assertThat(qa.hasSkill(MEMORY)).isFalse();
        assertThat(modeling.hasSkill(MEMORY)).isTrue();
        assertThat(agent.skills(SessionStore.QA).hasSkill(MEMORY)).isTrue();
    }
}
