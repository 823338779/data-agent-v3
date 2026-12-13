package com.dataagent.app.knowledge;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import com.dataagent.model.knowledge.KnowledgeChunk;
import com.dataagent.model.knowledge.KnowledgeDocumentVersion;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class RetrievalCaptureTest {
    @Test
    void everyExperimentChunkMatchesItsSearchableDocumentVersion() {
        MarkdownDocumentChunker chunker = new MarkdownDocumentChunker(800, 150);
        UUID user = UUID.randomUUID();
        UUID kb = UUID.randomUUID();
        UUID first = UUID.randomUUID();
        UUID second = UUID.randomUUID();
        List<KnowledgeChunk> chunks = new ArrayList<>(chunker.chunk(user, kb, "实验库", first,
                "提货", "## 凭证\n核对号码\n## 代领\n登记信息"));
        chunks.addAll(chunker.chunk(user, kb, "实验库", second, "安装", "## 改期\n联系售后"));
        InMemoryKnowledgeDocumentService documents = RetrievalCapture.indexedDocuments(chunks);
        Set<KnowledgeDocumentVersion> versions = chunks.stream()
                .map(c -> new KnowledgeDocumentVersion(c.documentId(), c.knowledgeBaseId(), c.contentHash()))
                .collect(Collectors.toSet());
        assertEquals(2, versions.size());
        assertEquals(versions, documents.findSearchableVersions(user, List.of(first, second)));
    }
}
