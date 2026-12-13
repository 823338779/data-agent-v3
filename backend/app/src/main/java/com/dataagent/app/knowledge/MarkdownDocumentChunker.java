package com.dataagent.app.knowledge;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.dataagent.app.config.RagProperties;
import com.dataagent.model.knowledge.KnowledgeChunk;
import com.dataagent.model.knowledge.MarkdownSection;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.util.Assert;
import org.springframework.util.StringUtils;

/** 按 Markdown 标题层级与滑动窗口切分长文档，同时为倒排与向量提供同源片段。 */
@Component
@ConditionalOnProperty(prefix = "app.rag", name = "enabled", havingValue = "true", matchIfMissing = true)
public class MarkdownDocumentChunker {

    private static final Pattern ATX_HEADING = Pattern.compile("^(#{1,6})\\s+(.+?)\\s*#*$");

    private final int maxChars;
    private final int overlapChars;

    @Autowired
    public MarkdownDocumentChunker(RagProperties properties) {
        this(properties.getChunk().getMaxChars(), properties.getChunk().getOverlapChars());
    }

    public MarkdownDocumentChunker(int maxChars, int overlapChars) {
        Assert.isTrue(maxChars > 0, "maxChars 必须大于 0");
        Assert.isTrue(overlapChars >= 0 && overlapChars < maxChars, "overlapChars 必须大于等于 0 且小于 maxChars");
        this.maxChars = maxChars;
        this.overlapChars = overlapChars;
    }

    public List<KnowledgeChunk> chunk(UUID userId, UUID knowledgeBaseId, String knowledgeBaseName,
            UUID documentId, String documentTitle, String markdownContent) {
        if (!StringUtils.hasText(markdownContent)) {
            return List.of();
        }
        return chunk(userId, knowledgeBaseId, knowledgeBaseName, documentId, documentTitle, markdownContent,
                KnowledgeBaseService.sha256Hex(markdownContent));
    }

    List<KnowledgeChunk> chunk(UUID userId, UUID knowledgeBaseId, String knowledgeBaseName,
            UUID documentId, String documentTitle, String markdownContent, String contentHash) {
        List<MarkdownSection> sections = parseSections(markdownContent);
        List<KnowledgeChunk> chunks = new ArrayList<>();
        int chunkIndex = 0;
        for (MarkdownSection section : sections) {
            List<String> pieces = splitWithOverlap(section.body());
            for (String piece : pieces) {
                if (!StringUtils.hasText(piece)) {
                    continue;
                }
                chunks.add(new KnowledgeChunk(
                        KnowledgeChunk.buildChunkId(documentId, chunkIndex),
                        userId,
                        knowledgeBaseId,
                        knowledgeBaseName,
                        documentId,
                        documentTitle,
                        section.headingPath(),
                        chunkIndex,
                        piece,
                        contentHash));
                chunkIndex++;
            }
        }
        return chunks;
    }

    public static String embeddingInput(KnowledgeChunk chunk) {
        return embeddingInput(chunk.documentTitle(), chunk.headingPath(), chunk.content());
    }

    static String embeddingInput(String title, String headingPath, String content) {
        StringBuilder sb = new StringBuilder();
        if (StringUtils.hasText(title)) {
            sb.append(title.trim()).append('\n');
        }
        if (StringUtils.hasText(headingPath)) {
            sb.append(headingPath.trim()).append('\n');
        }
        sb.append(content);
        return sb.toString();
    }

    private List<MarkdownSection> parseSections(String markdown) {
        List<MarkdownSection> sections = new ArrayList<>();
        String[] headingStack = new String[6];
        StringBuilder currentBody = new StringBuilder();
        String currentHeadingPath = "";
        String activeFence = null;

        String[] lines = markdown.replace("\r\n", "\n").split("\n", -1);
        for (String line : lines) {
            String trimmed = line.trim();
            if (activeFence == null) {
                if (trimmed.startsWith("```") || trimmed.startsWith("~~~")) {
                    activeFence = trimmed.substring(0, 3);
                } else {
                    Matcher matcher = ATX_HEADING.matcher(line);
                    if (matcher.matches()) {
                        flushSection(sections, currentHeadingPath, currentBody);
                        int level = matcher.group(1).length();
                        headingStack[level - 1] = matcher.group(2).trim();
                        for (int i = level; i < headingStack.length; i++) {
                            headingStack[i] = null;
                        }
                        currentHeadingPath = buildHeadingPath(headingStack);
                        currentBody.append(line).append('\n');
                        continue;
                    }
                }
            } else if (trimmed.startsWith(activeFence)) {
                activeFence = null;
            }
            currentBody.append(line).append('\n');
        }
        flushSection(sections, currentHeadingPath, currentBody);
        return sections;
    }

    private static void flushSection(List<MarkdownSection> sections, String headingPath, StringBuilder body) {
        String text = body.toString().trim();
        body.setLength(0);
        if (!text.isEmpty()) {
            sections.add(new MarkdownSection(headingPath, text));
        }
    }

    private static String buildHeadingPath(String[] stack) {
        List<String> parts = new ArrayList<>();
        for (String part : stack) {
            if (StringUtils.hasText(part)) {
                parts.add(part);
            }
        }
        return String.join(" > ", parts);
    }

    private List<String> splitWithOverlap(String text) {
        String trimmed = text.trim();
        if (trimmed.length() <= maxChars) {
            return List.of(trimmed);
        }
        List<String> result = new ArrayList<>();
        int start = 0;
        int length = trimmed.length();
        while (start < length) {
            int maxEnd = Math.min(start + maxChars, length);
            int end = maxEnd == length ? length : findBreakPoint(trimmed, start, maxEnd);
            String slice = trimmed.substring(start, end).trim();
            if (!slice.isEmpty()) {
                result.add(slice);
            }
            if (end >= length) {
                break;
            }
            int nextStart = Math.max(start + 1, end - overlapChars);
            start = nextStart;
        }
        return result;
    }

    private int findBreakPoint(String text, int start, int maxEnd) {
        int minAcceptable = start + Math.max(1, maxChars / 3);
        int paragraphBreak = text.lastIndexOf("\n\n", maxEnd);
        if (paragraphBreak >= minAcceptable) {
            return paragraphBreak;
        }
        int lineBreak = text.lastIndexOf('\n', maxEnd);
        if (lineBreak >= minAcceptable) {
            return lineBreak;
        }
        for (int i = maxEnd; i >= minAcceptable; i--) {
            char ch = text.charAt(i - 1);
            if (ch == '。' || ch == '！' || ch == '？' || ch == '.' || ch == '!' || ch == '?' || ch == ';' || ch == '；') {
                return i;
            }
        }
        return maxEnd;
    }
}
