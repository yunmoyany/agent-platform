package com.agent.platform.service;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class TextChunkerTest {

    private final TextChunker chunker = new TextChunker();

    @Test
    void shouldSplitLongParagraphWithOverlap() {
        String longText = "这是一段用于测试滑窗切分和重叠窗口的长文本。".repeat(40);
        List<String> chunks = chunker.chunk(longText, 200, 40);
        assertTrue(chunks.size() >= 4, "Should produce multiple chunks");
        for (String c : chunks) {
            assertTrue(c.length() <= 200, "Each chunk must respect target size");
        }
        // Verify overlap continuity between chunk 0 tail and chunk 1 head
        String tail = chunks.get(0).substring(chunks.get(0).length() - 20);
        assertTrue(chunks.get(1).contains(tail), "Adjacent chunks should share overlap content");
    }

    @Test
    void shouldHandleMarkdownHeadingsAndEmptyInput() {
        assertTrue(chunker.chunk("   ", 300, 50).isEmpty());
        String md = "# 标题一\n第一段内容。\n\n## 标题二\n第二段内容。";
        List<String> chunks = chunker.chunk(md, 300, 50);
        assertEquals(1, chunks.size());
        assertTrue(chunks.get(0).contains("标题一"));
        assertTrue(chunks.get(0).contains("标题二"));
    }
}
