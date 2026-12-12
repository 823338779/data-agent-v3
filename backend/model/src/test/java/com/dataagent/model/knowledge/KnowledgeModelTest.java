package com.dataagent.model.knowledge;

import java.util.UUID;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class KnowledgeModelTest {

    @Test
    void chunkIdUsesDeterministicDocumentAndIndexFormat() {
        UUID docId = UUID.fromString("11111111-1111-1111-1111-111111111111");
        assertEquals("11111111-1111-1111-1111-111111111111#3", KnowledgeChunk.buildChunkId(docId, 3));
    }

    @Test
    void contextKeysAreStableAndDistinct() {
        assertEquals("rag.initialHits", KnowledgeContextKeys.INITIAL_HITS);
        assertEquals("rag.retrievalQuery", KnowledgeContextKeys.RETRIEVAL_QUERY);
    }
}
