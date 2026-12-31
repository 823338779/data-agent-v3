package com.dataagent.persistence.entity;

import com.dataagent.model.git.GitRepositoryBranch;
import com.dataagent.model.persistence.ConversationSummary;
import java.time.Instant;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ChatSessionEntityTest {

    @Test
    void toSummaryMapsFieldsWithAndWithoutGitSelection() {
        Instant updatedAt = Instant.parse("2026-12-30T12:00:00Z");
        ChatSessionEntity session = new ChatSessionEntity();
        session.setSessionId("s-1");
        session.setTitle("GMV 口径");
        session.setUpdatedAt(updatedAt);

        ConversationSummary unboundSummary = session.toSummary();
        assertEquals("s-1", unboundSummary.getSessionId());
        assertEquals("GMV 口径", unboundSummary.getTitle());
        assertEquals(updatedAt, unboundSummary.getUpdatedAt());
        assertNull(unboundSummary.getGitBranch());

        session.setGitRepository("org/repo");
        session.setGitBranch("feat/gmv");
        assertEquals(new GitRepositoryBranch("org/repo", "feat/gmv"), session.toSummary().getGitBranch());
    }
}
