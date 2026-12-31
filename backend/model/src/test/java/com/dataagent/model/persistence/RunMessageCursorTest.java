package com.dataagent.model.persistence;

import com.dataagent.model.account.AccountIdentity;
import java.util.UUID;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RunMessageCursorTest {

    @Test
    void holdsRunOwnershipAndMessagePosition() {
        AccountIdentity identity = new AccountIdentity(UUID.randomUUID());
        RunMessageCursor cursor = new RunMessageCursor(identity, "run-1", 3, 2);
        assertEquals(identity, cursor.identity());
        assertEquals("run-1", cursor.runId());
        assertEquals(3, cursor.messageSequence());
        assertEquals(2, cursor.modelIteration());
    }
}
