package com.dataagent.tool.git;

import com.dataagent.model.git.GitRepositoryException;
import java.io.*;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.function.Consumer;

/** 扫描 UTF-8 文本，即使单行很长也只保存可返回的前缀和命中附近的片段。 */
final class GitText {
    static final int MAX_RESPONSE_BYTES = 16 * 1024;
    static final int MAX_TEXT_CHARS = 16 * 1024;
    static final int MATCH_CONTEXT_CHARS = 120;

    static void scan(InputStream input, String query, Consumer<GitScannedLine> consumer) throws IOException {
        InputStreamReader reader = new InputStreamReader(input, StandardCharsets.UTF_8.newDecoder());
        char[] buffer = new char[4096];
        int lineNumber = 1;
        boolean previousCarriageReturn = false;
        GitLineBuffer line = new GitLineBuffer(query);
        try {
            for (int count; (count = reader.read(buffer)) != -1;) {
                int start = 0;
                for (int i = 0; i < count; i++) {
                    char c = buffer[i];
                    if (c == '\r' || c == '\n') {
                        line.append(buffer, start, i - start);
                        if (c != '\n' || !previousCarriageReturn) {
                            consumer.accept(line.finish(lineNumber++));
                            line = new GitLineBuffer(query);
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

    private static GitRepositoryException notText() {
        return new GitRepositoryException("NOT_TEXT", "该文件不是可读取的 UTF-8 文本");
    }

    static String excerpt(String text, int matchStartIndex, int matchLength) {
        int start = Math.max(0, matchStartIndex - MATCH_CONTEXT_CHARS);
        int end = Math.min(text.length(), matchStartIndex + matchLength + MATCH_CONTEXT_CHARS);
        if (start < end && Character.isLowSurrogate(text.charAt(start))) start++;
        if (end > start && Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return (start > 0 ? "…" : "") + text.substring(start, end) + (end < text.length() ? "…" : "");
    }

    private GitText() {}
}
