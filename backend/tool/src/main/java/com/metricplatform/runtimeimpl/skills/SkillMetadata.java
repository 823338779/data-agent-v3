package com.metricplatform.runtimeimpl.skills;

import java.nio.file.Path;

/** 技能发现阶段只公开名称、适用场景和 SKILL.md 路径，不携带正文。 */
public record SkillMetadata(String name, String description, Path skillPath) { }
