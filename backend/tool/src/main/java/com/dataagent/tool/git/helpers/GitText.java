package com.dataagent.tool.git.helpers;

import com.dataagent.model.git.GitReadData;
import com.dataagent.model.git.GitReadLine;
import com.dataagent.model.git.GitRepositoryException;
import com.dataagent.model.git.GitSearchMatch;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** 按行读取 UTF-8 文件。超长行只保留可返回的前缀和搜索命中附近的片段。 */
final class GitText {
    static final int MAX_RESPONSE_BYTES = 16 * 1024;
    static final int MAX_TEXT_CHARS = 16 * 1024;
    private static final int MATCH_CONTEXT_CHARS = 120;
    private final InputStreamReader reader;
    private final char[] buffer = new char[4096];
    private int position;
    private int limit;
    private int lineNumber;
    private boolean skipLf;

    GitText(byte[] bytes) {
        reader = new InputStreamReader(new ByteArrayInputStream(bytes), StandardCharsets.UTF_8.newDecoder());
    }

    static void validate(byte[] bytes) {
        GitText text = new GitText(bytes);
        while (text.readBlock()) {
            // 只校验编码和控制字符，保留原文件的换行格式。
        }
    }

    private boolean readBlock() {
        try {
            limit = reader.read(buffer);
        } catch (IOException invalidUtf8) {
            throw notText();
        }
        position = 0;
        for (int i = 0; i < limit; i++) {
            if (Character.isISOControl(buffer[i]) && !Character.isWhitespace(buffer[i])) throw notText();
        }
        return limit > 0;
    }

    private static GitRepositoryException notText() {
        return new GitRepositoryException("NOT_TEXT", "该文件不是可读取的 UTF-8 文本");
    }

    GitScannedLine nextLine(String query) {
        if (position >= limit && !readBlock()) return null;
        if (skipLf && buffer[position] == '\n') {
            position++;
            if (position == limit && !readBlock()) return null;
        }
        StringBuilder prefix = new StringBuilder();
        boolean truncated = false;
        String tail = "";
        String match = null;
        do {
            int start = position;
            while (position < limit && buffer[position] != '\r' && buffer[position] != '\n') position++;
            int length = position - start;
            int keep = Math.min(length, MAX_TEXT_CHARS - prefix.length());
            prefix.append(buffer, start, keep);
            truncated |= keep < length;
            if (query != null && match == null) {
                // 保留上一块末尾，使跨块的关键词和前文仍能匹配。
                String window = tail + new String(buffer, start, length);
                int index = window.indexOf(query);
                if (index >= 0) match = excerpt(window, index, query.length());
                else tail = window.substring(Math.max(0, window.length() - query.length() - MATCH_CONTEXT_CHARS));
            }
            if (position < limit) {
                skipLf = buffer[position++] == '\r';
                break;
            }
        } while (readBlock());
        if (truncated && Character.isHighSurrogate(prefix.charAt(prefix.length() - 1))) {
            prefix.setLength(prefix.length() - 1);
        }
        String text = prefix.toString();
        if (match != null && !truncated) match = excerpt(text, text.indexOf(query), query.length());
        return new GitScannedLine(++lineNumber, text, truncated, match);
    }

    GitReadData read(String path, int startLine, Integer endLine) {
        List<GitReadLine> lines = new ArrayList<>();
        int bytes = 0;
        Integer next = null;
        for (GitScannedLine line; (line = nextLine(null)) != null;) {
            if (lineNumber < startLine || next != null) continue;
            bytes += line.text().getBytes(StandardCharsets.UTF_8).length + (lines.isEmpty() ? 0 : 1);
            if (line.prefixTruncated() || bytes > MAX_RESPONSE_BYTES || lines.size() == 200
                    || endLine != null && lineNumber > endLine) {
                if (lines.isEmpty()) throw new GitRepositoryException("LINE_TOO_LONG", "该行超过单次读取上限 16 KiB");
                next = lineNumber;
            } else {
                lines.add(new GitReadLine(lineNumber, line.text()));
            }
        }
        if (startLine > lineNumber && !(lineNumber == 0 && startLine == 1)) {
            throw new GitRepositoryException("INVALID_ARGUMENT", "起始行超出文件范围");
        }
        return new GitReadData(path, startLine, startLine + lines.size() - 1, lineNumber, lines, next);
    }

    void search(String path, String query, GitResultPageAccumulator<GitSearchMatch> page) {
        String before = null;
        GitScannedLine line = nextLine(query);
        while (line != null) {
            GitScannedLine after = nextLine(query);
            if (line.matchExcerpt() != null && !page.hasMore) {
                GitSearchMatch hit = new GitSearchMatch(path, line.lineNumber(), line.matchExcerpt(), before,
                        after == null ? null : after.preview());
                page.add(hit, path, hit.line().toString(), hit.text(), before, hit.after());
            }
            before = line.preview();
            line = after;
        }
    }

    static String excerpt(String text, int matchStartIndex, int matchLength) {
        int start = Math.max(0, matchStartIndex - MATCH_CONTEXT_CHARS);
        int end = Math.min(text.length(), matchStartIndex + matchLength + MATCH_CONTEXT_CHARS);
        if (start < end && Character.isLowSurrogate(text.charAt(start))) start++;
        if (end > start && Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return (start > 0 ? "…" : "") + text.substring(start, end) + (end < text.length() ? "…" : "");
    }
}
