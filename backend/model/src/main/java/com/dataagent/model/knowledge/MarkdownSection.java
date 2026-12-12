package com.dataagent.model.knowledge;

/** Markdown 结构解析后的单个章节文本。 */
public record MarkdownSection(String headingPath, String body) {
}
