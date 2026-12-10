package com.dataagent.tool.git;

import java.io.*;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

/** 扫描 UTF-8 文本，即使单行很长也只保存可返回的前缀和命中附近的片段。 */
final class GitText {
    static final int PAGE_BYTES = 16 * 1024;
    private static final int CONTEXT = 120;

    record Line(int number, String text, boolean tooLong, String match) {
        String preview() { return excerpt(text, 0, 0); }
    }

    static void scan(InputStream input, String query, Consumer<Line> consumer) throws IOException {
        InputStreamReader reader = new InputStreamReader(input, StandardCharsets.UTF_8.newDecoder());
        char[] buffer = new char[4096];
        int number = 1;
        boolean previousCR = false;
        LineBuffer line = new LineBuffer(query);
        try {
            for (int count; (count = reader.read(buffer)) != -1;) {
                int start = 0;
                for (int i = 0; i < count; i++) {
                    char c = buffer[i];
                    if (c == '\r' || c == '\n') {
                        line.append(buffer, start, i - start);
                        if (c != '\n' || !previousCR) {
                            consumer.accept(line.finish(number++));
                            line = new LineBuffer(query);
                        }
                        start = i + 1;
                    } else if (Character.isISOControl(c) && !Character.isWhitespace(c)) {
                        throw notText();
                    }
                    previousCR = c == '\r';
                }
                line.append(buffer, start, count - start);
            }
            if (!line.prefix.isEmpty()) consumer.accept(line.finish(number));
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
        String tail = "", match;
        boolean tooLong;

        LineBuffer(String query) { this.query = query; }

        void append(char[] buffer, int start, int length) {
            if (length == 0) return;
            int keep = Math.min(length, PAGE_BYTES - prefix.length());
            prefix.append(buffer, start, keep);
            tooLong |= keep < length;
            if (query == null || match != null) return;
            String window = tail + new String(buffer, start, length);
            int index = window.indexOf(query);
            if (index >= 0) {
                match = excerpt(window, index, query.length());
            } else {
                tail = window.substring(Math.max(0, window.length() - query.length() - CONTEXT));
            }
        }

        Line finish(int number) {
            String text = prefix.toString();
            if (tooLong && Character.isHighSurrogate(text.charAt(text.length() - 1))) {
                text = text.substring(0, text.length() - 1);
            }
            if (match != null && !tooLong) match = excerpt(text, text.indexOf(query), query.length());
            return new Line(number, text, tooLong, match);
        }
    }

    private static String excerpt(String text, int match, int length) {
        int start = Math.max(0, match - CONTEXT);
        int end = Math.min(text.length(), match + length + CONTEXT);
        if (start < end && Character.isLowSurrogate(text.charAt(start))) start++;
        if (end > start && Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return (start > 0 ? "…" : "") + text.substring(start, end) + (end < text.length() ? "…" : "");
    }

    private GitText() {}
}
