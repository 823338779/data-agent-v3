package com.dataagent.tool.git;

import java.util.*;

final class GitSearchMatchCollector {
    private final GitResultPageAccumulator candidate;
    private final GitTreeEntry entry;

    GitSearchMatchCollector(GitResultPageAccumulator candidate, GitTreeEntry entry) {
        this.candidate = candidate;
        this.entry = entry;
    }

    GitScannedLine previous;
    String before;
    void accept(GitScannedLine line) {
        if (previous != null && previous.matchExcerpt() != null && !candidate.hasMore) {
            Map<String, Object> hit = new LinkedHashMap<>();
            hit.put("path", entry.path());
            hit.put("line", previous.lineNumber());
            hit.put("text", previous.matchExcerpt());
            if (before != null) hit.put("before", before);
            if (line != null) hit.put("after", line.preview());
            candidate.add(hit);
        }
        before = previous == null ? null : previous.preview();
        previous = line;
    }
}
