package com.dataagent.model.skills;

import com.dataagent.model.tool.ToolArgumentPatterns;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.swagger.v3.oas.annotations.media.Schema;
import org.springframework.ai.tool.annotation.ToolParam;

public record ReadSkillArguments(
        @JsonProperty("skill_name")
        @ToolParam(description = "技能目录中已注册的完整技能名，例如 dbt-mql-query。")
        @Schema(pattern = ToolArgumentPatterns.NON_BLANK)
        String skillName,
        @JsonProperty("reference")
        @ToolParam(required = false, description = "仅填该技能 references 目录下的文件名，例如 intent-to-mql.md。省略或留空时读取 SKILL.md 正文。")
        String reference) { }
