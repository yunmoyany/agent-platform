package com.agent.platform.chunkguard;

import com.agent.platform.common.BusinessException;
import com.agent.platform.service.DocumentParserService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Red-team guards for DocumentParserService: extension/magic mismatch is rejected first; corrupt
 * or encrypted bodies are converted to a fixed sanitized BusinessException without leaking server
 * temp paths, internal URLs or raw parser stack text; BOM and empty-input edges are covered.
 */
class DocumentParserGuardTest {

    private final DocumentParserService parser = new DocumentParserService();

    @Test
    void corruptPdfBodyThrowsFriendlySanitizedError(@TempDir Path tempDir) throws Exception {
        Path f = tempDir.resolve("corrupt.pdf");
        // Valid %PDF magic header, but a truncated / garbage body instead of a real trailer.
        Files.write(f, ("%PDF-1.4\n%garbage body without xref trailer or objects").getBytes(StandardCharsets.ISO_8859_1));

        BusinessException ex = assertThrows(BusinessException.class, () -> parser.parseText(f, "pdf"));
        assertEquals("BAD_REQUEST", ex.getErrorCode().name());
        assertTrue(ex.getMessage().contains("解析失败"), "message must be the fixed friendly hint: " + ex.getMessage());
        assertNoInternalLeak(ex.getMessage());
    }

    @Test
    void corruptDocxBodyThrowsFriendlySanitizedError(@TempDir Path tempDir) throws Exception {
        Path f = tempDir.resolve("corrupt.docx");
        // Valid ZIP/PK magic header, but the archive body is garbage.
        Files.write(f, new byte[]{0x50, 0x4B, 0x03, 0x04, 0x10, 0x00, 0x00, 0x00, 0x00, 0x00, 0x66, 0x6F, 0x6F});

        BusinessException ex = assertThrows(BusinessException.class, () -> parser.parseText(f, "docx"));
        assertEquals("BAD_REQUEST", ex.getErrorCode().name());
        assertTrue(ex.getMessage().contains("解析失败"), "message must be the fixed friendly hint: " + ex.getMessage());
        assertNoInternalLeak(ex.getMessage());
    }

    @Test
    void emptyFileIsRejectedBeforeParserTouchesIt(@TempDir Path tempDir) throws Exception {
        Path f = tempDir.resolve("empty.pdf");
        Files.write(f, new byte[0]);
        BusinessException ex = assertThrows(BusinessException.class, () -> parser.parseText(f, "pdf"));
        assertTrue(ex.getMessage().contains("文件内容为空"), ex.getMessage());
    }

    @Test
    void txtBomIsStripped(@TempDir Path tempDir) throws Exception {
        Path f = tempDir.resolve("note.txt");
        byte[] bom = {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF};
        byte[] body = "hello world".getBytes(StandardCharsets.UTF_8);
        byte[] all = new byte[bom.length + body.length];
        System.arraycopy(bom, 0, all, 0, bom.length);
        System.arraycopy(body, 0, all, bom.length, body.length);
        Files.write(f, all);

        assertEquals("hello world", parser.parseText(f, "txt"));
    }

    @Test
    void plainTextIsAcceptedUnchanged(@TempDir Path tempDir) throws Exception {
        Path f = tempDir.resolve("note.txt");
        Files.writeString(f, "hello world");
        assertEquals("hello world", parser.parseText(f, "txt"));
    }

    private static void assertNoInternalLeak(String message) {
        assertFalse(message.contains("/tmp"), "server temp path must not leak: " + message);
        assertFalse(message.contains("C:\\"), "server absolute path must not leak: " + message);
        assertFalse(message.toLowerCase().contains("jdbc:"), "internal datasource URL must not leak: " + message);
        assertFalse(message.contains("Exception"), "raw parser exception type must not echo: " + message);
    }
}
