package com.dataagent.tool.git;

import com.dataagent.model.git.GitSearchMatch;

final class GitSearchMatchCollector {
    private final GitResultPageAccumulator<GitSearchMatch> candidate;
    private final GitTreeEntry entry;

    GitSearchMatchCollector(GitResultPageAccumulator<GitSearchMatch> candidate, GitTreeEntry entry) {
        this.candidate = candidate;
        this.entry = entry;
    }

    GitScannedLine previous;
    String before;
    void accept(GitScannedLine line) {
        if (previous != null && previous.matchExcerpt() != null && !candidate.hasMore) {
            GitSearchMatch hit = new GitSearchMatch(entry.path(), previous.lineNumber(), previous.matchExcerpt(),
                    before, line == null ? null : line.preview());
            candidate.add(hit, hit.path(), hit.line().toString(), hit.text(), hit.before(), hit.after());
        }
        before = previous == null ? null : previous.preview();
        previous = line;
    }
}
