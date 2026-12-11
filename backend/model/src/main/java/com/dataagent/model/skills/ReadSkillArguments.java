package com.dataagent.model.skills;

import com.fasterxml.jackson.annotation.JsonProperty;
import org.springframework.ai.tool.annotation.ToolParam;

public record ReadSkillArguments(
        @JsonProperty("skill_name")
        @ToolParam(description = "技能目录中的准确名称，不是文件路径或工具名称") String skillName,
        @JsonProperty("reference")
        @ToolParam(required = false, description = "可选，技能正文指引的 references 目录下的参考文档名，例如 intent-to-mql.md") String reference) { }
