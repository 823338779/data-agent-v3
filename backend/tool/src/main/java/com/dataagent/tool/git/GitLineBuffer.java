package com.dataagent.tool.git;

import static com.dataagent.tool.git.GitText.MAX_TEXT_CHARS;
import static com.dataagent.tool.git.GitText.MATCH_CONTEXT_CHARS;
import static com.dataagent.tool.git.GitText.excerpt;

final class GitLineBuffer {
    final String query;
    final StringBuilder prefix = new StringBuilder();
    String searchWindowTail = "", matchExcerpt;
    boolean prefixTruncated;

    GitLineBuffer(String query) { this.query = query; }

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

    GitScannedLine finish(int lineNumber) {
        String text = prefix.toString();
        if (prefixTruncated && Character.isHighSurrogate(text.charAt(text.length() - 1))) {
            text = text.substring(0, text.length() - 1);
        }
        if (matchExcerpt != null && !prefixTruncated) matchExcerpt = excerpt(text, text.indexOf(query), query.length());
        return new GitScannedLine(lineNumber, text, prefixTruncated, matchExcerpt);
    }
}
