package com.datagent.agent;

import com.alibaba.cloud.ai.graph.agent.hook.skills.SkillsAgentHook;
import com.alibaba.cloud.ai.graph.skills.registry.classpath.ClasspathSkillRegistry;
import com.datagent.persistence.SessionStore;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.core.io.Resource;
import org.springframework.util.FileSystemUtils;

/** 提供聊天入口共用的 Agent 标识、模型名、系统指令和原生技能配置。 */
public final class AgentDefinition {
    /** 当前产品共用的 Agent 标识，用于会话归属和平台绑定。 */
    public static final String GENERAL = "general";
    private static final String ASSET_INSTRUCTIONS = "{{assetInstructions}}";
    private static final String QA = "按环境的已部署资产核实指标口径。";
    private static final String MODELING = "先读取 dbt-modeling 技能，核对被引用指标和 expr 后再回答。";
    private static final String MODELING_SKILL = "dbt-modeling", ASSET_SKILL = "asset-discovery";
    private static final String SKILL_CACHE_PREFIX = "data-agent-skills-";
    private static final String CATALOG = "## 可用技能\n<available_skills>\n{skills_list}\n</available_skills>";
    /** 本实例独享的技能资源副本目录，供框架在目录中展示支持文件路径。 */
    private Path skillFiles;
    /** 当前部署配置的模型名。 */
    private final String model;
    /** 随应用打包的系统提示模板。 */
    private final String template;

    /** 两种会话登记给 ReactAgent 的原生工具。 */
    private final List<ToolCallback> qaTools, modelingTools;

    public AgentDefinition(String model, Resource prompt, List<ToolCallback> qaTools, List<ToolCallback> modelingTools) throws IOException {
        this.qaTools = List.copyOf(qaTools);
        this.modelingTools = List.copyOf(modelingTools);
        this.model = model;
        this.template = prompt.getContentAsString(StandardCharsets.UTF_8).strip();
    }

    public String key() { return GENERAL; }

    public String model() { return model; }

    ReactConversation conversation(String mode) {
        return new ReactConversation(skills(mode), SessionStore.MODELING.equals(mode) ? modelingTools : qaTools);
    }

    String instructions(boolean modeling) {
        // 按本次会话的业务模式填入相应的工具说明。
        return template.replace(ASSET_INSTRUCTIONS, modeling ? MODELING : QA);
    }

    /** 每轮使用独立的注册表，模式过滤和 disable_skill 只影响本轮。 */
    synchronized SkillsAgentHook skills(String mode) {
        // 框架扫描类路径时复制支持文件，同一实例内串行写入自己的临时目录。
        if (skillFiles == null) {
            try {
                skillFiles = Files.createTempDirectory(SKILL_CACHE_PREFIX);
            } catch (IOException error) {
                throw new IllegalStateException("无法创建技能资源目录", error);
            }
        }
        ClasspathSkillRegistry registry = ClasspathSkillRegistry.builder()
                .basePath(skillFiles.toString()).systemPromptTemplate(CATALOG).build();
        try {
            registry.disable(SessionStore.MODELING.equals(mode) ? ASSET_SKILL : MODELING_SKILL);
            return SkillsAgentHook.builder().skillRegistry(registry).build();
        } finally {
            // 注册表已缓存正文并复制支持文件，可以释放本轮扫描打开的 JAR 文件系统。
            registry.close();
        }
    }

    @PreDestroy
    void removeSkillFiles() throws IOException {
        // 仅清理本实例通过 createTempDirectory 创建的资源副本。
        FileSystemUtils.deleteRecursively(skillFiles);
    }
}
