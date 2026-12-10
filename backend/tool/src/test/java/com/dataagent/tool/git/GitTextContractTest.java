package com.dataagent.tool.git;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class GitTextContractTest {
    @Test void chinesePrefixUsesUtf16Units() throws Exception {
        GitText.ScannedLine scanned = scan("中".repeat(16385)).get(0);
        assertEquals(16384, scanned.text().length());
        assertTrue(scanned.prefixTruncated());
    }
    @Test void surrogatePairIsNotCutByScanner() throws Exception {
        GitText.ScannedLine scanned = scan("a".repeat(16383) + "😀x").get(0);
        assertEquals(16383, scanned.text().length());
        assertFalse(Character.isHighSurrogate(scanned.text().charAt(16382)));
        assertTrue(scanned.prefixTruncated());
    }
    @Test void crlfCountsAsOneLine() throws Exception {
        assertEquals(List.of(1, 2), scan("甲\r\n乙\n").stream().map(GitText.ScannedLine::lineNumber).toList());
    }
    private static List<GitText.ScannedLine> scan(String text) throws Exception {
        List<GitText.ScannedLine> lines = new ArrayList<>();
        GitText.scan(new ByteArrayInputStream(text.getBytes(StandardCharsets.UTF_8)), null, lines::add);
        return lines;
    }
}
