package com.datagent.agent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.springframework.core.io.ClassPathResource;

/** Agent 的标识、系统指令和模型名。 */
public record AgentDefinition(String key, String instructions, String model) {
    public static final String GENERAL = "general";
    /** 主对话的角色、任务和工具调用规则。 */
    private static final String TEMPLATE = "prompts/general-system.md";

    private static final String ASSET_RULE = "{{assetInstructions}}";
    private static final String QA_RULE = "查资产先加载 asset-discovery。“我有哪些”选 QUERYABLE，末页用用户的语言作答。";
    private static final String MODELING_RULE = "在会话的任务分支上工作。读懂或编辑模型先加载 dbt-modeling，用 Git 核实当前源码。解释派生指标时，在同一 SHA 的模型 YAML 中逐一核实被引用指标的 agg、expr，再按表达式追查 SQL；只找到引用名时说明证据范围。";

    public String instructions() { return instructions(false); }
    public String instructions(boolean modeling) {
        // 不同会话共用任务补充、错误处理与文件原文的解释规则。
        return instructions.replace(ASSET_RULE, modeling ? MODELING_RULE : QA_RULE);
    }

    public static AgentDefinition general(String modelName) {
        // Agent 初始化时加载固定指令，每次请求再附上技能目录和记忆快照。
        try {
            String instructions = new ClassPathResource(TEMPLATE).getContentAsString(StandardCharsets.UTF_8);
            return new AgentDefinition(GENERAL, instructions.replace("\r\n", "\n").strip(), modelName);
        } catch (IOException unavailable) {
            throw new IllegalStateException("通用系统提示词无法读取", unavailable);
        }
    }
}
