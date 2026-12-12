package com.dataagent.tool.git;

import com.dataagent.model.git.GitReadLine;
import com.dataagent.model.git.GitRepositoryException;
import java.nio.charset.StandardCharsets;
import java.util.*;

final class GitReadLinesCollector {
    private final int startLine;
    private final long last;

    GitReadLinesCollector(int startLine, long last) {
        this.startLine = startLine;
        this.last = last;
    }

    final List<GitReadLine> lines = new ArrayList<>();
    int totalLineCount, returnedBytes;
    Integer nextLineNumber;
    void accept(GitScannedLine line) {
        totalLineCount = line.lineNumber();
        if (totalLineCount < startLine || nextLineNumber != null) return;
        int size = line.text().getBytes(StandardCharsets.UTF_8).length + (lines.isEmpty() ? 0 : 1);
        if (totalLineCount > last || line.prefixTruncated() || returnedBytes + size > GitText.MAX_RESPONSE_BYTES) {
            if (lines.isEmpty()) throw new GitRepositoryException("LINE_TOO_LONG", "该行超过单次读取上限 16 KiB");
            nextLineNumber = totalLineCount;
            return;
        }
        lines.add(new GitReadLine(totalLineCount, line.text()));
        returnedBytes += size;
    }
}
