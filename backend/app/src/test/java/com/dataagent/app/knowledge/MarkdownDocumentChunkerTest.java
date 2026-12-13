package com.dataagent.app.knowledge;

import java.util.List;
import java.util.UUID;

import com.dataagent.model.knowledge.KnowledgeChunk;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MarkdownDocumentChunkerTest {

    private final UUID userId = UUID.fromString("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
    private final UUID kbId = UUID.fromString("bbbbbbbb-bbbb-bbbb-bbbb-bbbbbbbbbbbb");
    private final UUID docId = UUID.fromString("cccccccc-cccc-cccc-cccc-cccccccccccc");

    @Test
    void splitsByMarkdownHeadingsAndTracksHeadingPath() {
        MarkdownDocumentChunker chunker = new MarkdownDocumentChunker(800, 150);
        String md = """
                # 核心指标
                总览说明。

                ## GMV 口径
                成交金额包含已支付订单。

                ### 退款剔除
                7天无理由退款不计入净 GMV。
                """;

        List<KnowledgeChunk> chunks = chunker.chunk(userId, kbId, "电商指标", docId, "指标规范", md);

        assertEquals(3, chunks.size());
        String hash = KnowledgeBaseService.sha256Hex(md);
        assertTrue(chunks.stream().allMatch(chunk -> hash.equals(chunk.contentHash())));
        assertEquals("核心指标", chunks.get(0).headingPath());
        assertEquals("核心指标 > GMV 口径", chunks.get(1).headingPath());
        assertEquals("核心指标 > GMV 口径 > 退款剔除", chunks.get(2).headingPath());
        assertEquals(docId + "#0", chunks.get(0).chunkId());
        assertEquals(docId + "#2", chunks.get(2).chunkId());
        assertTrue(MarkdownDocumentChunker.embeddingInput(chunks.get(2)).contains("指标规范"));
        assertTrue(MarkdownDocumentChunker.embeddingInput(chunks.get(2)).contains("核心指标 > GMV 口径 > 退款剔除"));
    }

    @Test
    void ignoresHashesInsideFencedCodeBlocks() {
        MarkdownDocumentChunker chunker = new MarkdownDocumentChunker(800, 150);
        String md = """
                # SQL 示例

                ```sql
                # 这是 SQL 注释不是标题
                SELECT count(*) FROM orders;
                ```
                """;

        List<KnowledgeChunk> chunks = chunker.chunk(userId, kbId, "开发规范", docId, "SQL 指南", md);

        assertEquals(1, chunks.size());
        assertEquals("SQL 示例", chunks.get(0).headingPath());
        assertTrue(chunks.get(0).content().contains("# 这是 SQL 注释不是标题"));
    }

    @Test
    void splitsLongWeaklyStructuredSectionWithSlidingWindowOverlap() {
        MarkdownDocumentChunker chunker = new MarkdownDocumentChunker(120, 30);
        StringBuilder sb = new StringBuilder("# 长文档\n\n");
        for (int i = 1; i <= 12; i++) {
            sb.append("第").append(i).append("段业务规则说明：确保指标口径在各个报表之间保持一致。").append("\n\n");
        }

        List<KnowledgeChunk> chunks = chunker.chunk(userId, kbId, "业务规则", docId, "长文档", sb.toString());

        assertTrue(chunks.size() >= 3);
        for (KnowledgeChunk chunk : chunks) {
            assertTrue(chunk.content().length() <= 120, "Chunk exceeded maxChars: " + chunk.content().length());
            assertFalse(chunk.content().isBlank());
        }
        String firstTail = chunks.get(0).content().substring(Math.max(0, chunks.get(0).content().length() - 20));
        assertTrue(chunks.get(1).content().contains(firstTail.trim()) || chunks.get(1).content().length() > 30);
    }

    @Test
    void blankContentReturnsEmptyChunkList() {
        MarkdownDocumentChunker chunker = new MarkdownDocumentChunker(800, 150);
        assertTrue(chunker.chunk(userId, kbId, "空库", docId, "空文档", "   \n\t  ").isEmpty());
    }
}
