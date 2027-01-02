package com.dataagent.tool.git.helpers;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class GitTextContractTest {
    @Test void chinesePrefixUsesUtf16Units() {
        GitScannedLine scanned = scan("中".repeat(16385)).get(0);
        assertEquals(16384, scanned.text().length());
        assertTrue(scanned.prefixTruncated());
    }
    @Test void surrogatePairIsNotCutByScanner() {
        GitScannedLine scanned = scan("a".repeat(16383) + "😀x").get(0);
        assertEquals(16383, scanned.text().length());
        assertFalse(Character.isHighSurrogate(scanned.text().charAt(16382)));
        assertTrue(scanned.prefixTruncated());
    }
    @Test void crlfCountsAsOneLine() {
        assertEquals(List.of(1, 2), scan("甲\r\n乙\n").stream().map(GitScannedLine::lineNumber).toList());
    }

    @Test void crlfSplitAcrossBuffersKeepsTheFollowingEmptyLine() {
        List<GitScannedLine> lines = scan("x".repeat(4095) + "\r\n\n尾行");
        assertEquals(3, lines.size());
        assertEquals("", lines.get(1).text());
        assertEquals("尾行", lines.get(2).text());
    }

    @Test void searchesBeyondThePrefixAcrossBufferBoundaries() {
        GitText text = new GitText(("x".repeat(20479) + "目标文本").getBytes(StandardCharsets.UTF_8));
        GitScannedLine line = text.nextLine("目标");
        assertTrue(line.prefixTruncated());
        assertTrue(line.matchExcerpt().endsWith("目标文本"));
    }

    private static List<GitScannedLine> scan(String text) {
        List<GitScannedLine> lines = new ArrayList<>();
        GitText input = new GitText(text.getBytes(StandardCharsets.UTF_8));
        for (GitScannedLine line; (line = input.nextLine(null)) != null;) lines.add(line);
        return lines;
    }
}
