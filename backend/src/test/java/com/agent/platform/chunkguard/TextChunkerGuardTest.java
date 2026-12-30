package com.agent.platform.chunkguard;

import com.agent.platform.service.TextChunker;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Regression guards for TextChunker DoS / boundary hardening:
 * degenerate parameters must not hang or produce a zero/negative step; whitespace-only input yields
 * no chunks; long unbroken tokens are chunked linearly; BOM and surrogate pairs are handled safely.
 */
class TextChunkerGuardTest {

    private final TextChunker chunker = new TextChunker();

    @Test
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    void degenerateChunkParametersDoNotHang() {
        String text = "这是一段用于边界参数测试的中文正文段落，包含足够的字符以便被切分。".repeat(30);

        List<String> a = chunker.chunk(text, 0, 0);
        List<String> b = chunker.chunk(text, -5, -3);
        List<String> c = chunker.chunk(text, 1_000_000, 500);

        assertFalse(a.isEmpty());
        assertFalse(b.isEmpty());
        assertFalse(c.isEmpty());
        for (List<String> chunks : List.of(a, b, c)) {
            for (String chunk : chunks) {
                assertFalse(chunk.isBlank());
                assertTrue(chunk.length() <= 4000, "chunk must stay within clamped size: " + chunk.length());
            }
        }
    }

    @Test
    @Timeout(5)
    void whitespaceOnlyAndAllNewlinesProduceNoChunks() {
        assertTrue(chunker.chunk("\n".repeat(10_000), 300, 50).isEmpty());
        assertTrue(chunker.chunk("   \t\n\r  ", 300, 50).isEmpty());
        assertTrue(chunker.chunk("\n\n\n\n", 100, 20).isEmpty());
    }

    @Test
    @Timeout(value = 5, unit = TimeUnit.SECONDS)
    void continuousLongTokenIsChunkedLinearly() {
        // 200K chars without any space / newline / heading marker -> one oversized block.
        String token = "A".repeat(200_000);
        List<String> chunks = chunker.chunk(token, 300, 40);

        assertFalse(chunks.isEmpty());
        // Linear bound: number of slices is bounded by ceil(N / minStep), not O(N^2) chunks.
        assertTrue(chunks.size() <= 200_000 / 100 + 2, "chunk count must stay linear: " + chunks.size());
        for (String chunk : chunks) {
            assertFalse(chunk.isBlank());
            assertTrue(chunk.length() <= 300 + 2, "oversized chunk: " + chunk.length());
        }
    }

    @Test
    void leadingBomIsStrippedFromFirstChunk() {
        String body = "标题正文内容，用于验证 BOM 头不会进入入库切片。".repeat(3);
        List<String> chunks = chunker.chunk("\uFEFF" + body, 300, 40);
        assertFalse(chunks.isEmpty());
        for (String chunk : chunks) {
            assertFalse(chunk.contains("\uFEFF"), "BOM character must not appear in persisted chunk: " + chunk);
        }
    }

    @Test
    @Timeout(5)
    void emojiParagraphDoesNotSplitSurrogatePair() {
        String emoji = "😀🎉🚀";
        String text = (emoji + " 这是一段包含表情符号的长文本，用于校验切分边界不会拆开 UTF-16 代理对。").repeat(40);
        List<String> chunks = chunker.chunk(text, 200, 40);

        assertFalse(chunks.isEmpty());
        for (String chunk : chunks) {
            assertNoLoneSurrogate(chunk);
        }
    }

    @Test
    void overlapZeroStillPacksParagraphs() {
        // Compatibility: overlap=0 must remain a valid configuration.
        String a = "第一段独立答案内容，用于验证零重叠切分仍然按段落成块。".repeat(4);
        String b = "第二段独立答案内容，与前一段之间用空行分隔，互不重叠。".repeat(4);
        List<String> chunks = chunker.chunk(a + "\n\n" + b, 150, 0);
        assertEquals(2, chunks.size());
        assertTrue(chunks.get(0).contains("第一段"));
        assertTrue(chunks.get(1).contains("第二段"));
    }

    private static void assertNoLoneSurrogate(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isHighSurrogate(c)) {
                assertTrue(i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1)),
                        "high surrogate must be paired with a low surrogate");
                i++;
            } else if (Character.isLowSurrogate(c)) {
                fail("lone low surrogate at index " + i);
            }
        }
    }
}
