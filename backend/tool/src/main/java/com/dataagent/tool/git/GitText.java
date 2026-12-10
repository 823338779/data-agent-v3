package com.dataagent.tool.git;

import java.io.*;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

/** 扫描 UTF-8 文本，即使单行很长也只保存可返回的前缀和命中附近的片段。 */
final class GitText {
    static final int MAX_RESPONSE_BYTES = 16 * 1024;
    static final int MAX_TEXT_CHARS = 16 * 1024;
    private static final int MATCH_CONTEXT_CHARS = 120;

    record ScannedLine(int lineNumber, String text, boolean prefixTruncated, String matchExcerpt) {
        String preview() { return excerpt(text, 0, 0); }
    }

    static void scan(InputStream input, String query, Consumer<ScannedLine> consumer) throws IOException {
        InputStreamReader reader = new InputStreamReader(input, StandardCharsets.UTF_8.newDecoder());
        char[] buffer = new char[4096];
        int lineNumber = 1;
        boolean previousCarriageReturn = false;
        LineBuffer line = new LineBuffer(query);
        try {
            for (int count; (count = reader.read(buffer)) != -1;) {
                int start = 0;
                for (int i = 0; i < count; i++) {
                    char c = buffer[i];
                    if (c == '\r' || c == '\n') {
                        line.append(buffer, start, i - start);
                        if (c != '\n' || !previousCarriageReturn) {
                            consumer.accept(line.finish(lineNumber++));
                            line = new LineBuffer(query);
                        }
                        start = i + 1;
                    } else if (Character.isISOControl(c) && !Character.isWhitespace(c)) {
                        throw notText();
                    }
                    previousCarriageReturn = c == '\r';
                }
                line.append(buffer, start, count - start);
            }
            if (!line.prefix.isEmpty()) consumer.accept(line.finish(lineNumber));
        } catch (CharacterCodingException invalid) {
            throw notText();
        }
    }

    private static GitRepository.GitRepositoryException notText() {
        return new GitRepository.GitRepositoryException("NOT_TEXT", "该文件不是可读取的 UTF-8 文本");
    }

    private static final class LineBuffer {
        final String query;
        final StringBuilder prefix = new StringBuilder();
        String searchWindowTail = "", matchExcerpt;
        boolean prefixTruncated;

        LineBuffer(String query) { this.query = query; }

        void append(char[] buffer, int start, int length) {
            if (length == 0) return;
            int keep = Math.min(length, MAX_TEXT_CHARS - prefix.length());
            prefix.append(buffer, start, keep);
            prefixTruncated |= keep < length;
            if (query == null || matchExcerpt != null) return;
            String window = searchWindowTail + new String(buffer, start, length);
            int index = window.indexOf(query);
            if (index >= 0) {
                matchExcerpt = excerpt(window, index, query.length());
            } else {
                searchWindowTail = window.substring(Math.max(0, window.length() - query.length() - MATCH_CONTEXT_CHARS));
            }
        }

        ScannedLine finish(int lineNumber) {
            String text = prefix.toString();
            if (prefixTruncated && Character.isHighSurrogate(text.charAt(text.length() - 1))) {
                text = text.substring(0, text.length() - 1);
            }
            if (matchExcerpt != null && !prefixTruncated) matchExcerpt = excerpt(text, text.indexOf(query), query.length());
            return new ScannedLine(lineNumber, text, prefixTruncated, matchExcerpt);
        }
    }

    private static String excerpt(String text, int matchStartIndex, int matchLength) {
        int start = Math.max(0, matchStartIndex - MATCH_CONTEXT_CHARS);
        int end = Math.min(text.length(), matchStartIndex + matchLength + MATCH_CONTEXT_CHARS);
        if (start < end && Character.isLowSurrogate(text.charAt(start))) start++;
        if (end > start && Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return (start > 0 ? "…" : "") + text.substring(start, end) + (end < text.length() ? "…" : "");
    }

    private GitText() {}
}
