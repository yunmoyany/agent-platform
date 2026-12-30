package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * KB-08: extension/magic-byte mismatch is rejected before the parser touches the file.
 */
class DocumentParserGuardFixTest {

    private final DocumentParserService parser = new DocumentParserService();

    @Test
    void pdfWithFakeHeaderIsRejected(@TempDir Path tempDir) throws Exception {
        Path f = tempDir.resolve("fake.pdf");
        Files.writeString(f, "not a pdf at all");
        BusinessException ex = assertThrows(BusinessException.class, () -> parser.parseText(f, "pdf"));
        assertTrue(ex.getMessage().contains("魔数"));
    }

    @Test
    void docxWithFakeHeaderIsRejected(@TempDir Path tempDir) throws Exception {
        Path f = tempDir.resolve("fake.docx");
        Files.writeString(f, "not a zip/docx");
        BusinessException ex = assertThrows(BusinessException.class, () -> parser.parseText(f, "docx"));
        assertTrue(ex.getMessage().contains("魔数"));
    }

    @Test
    void plainTextIsAccepted(@TempDir Path tempDir) throws Exception {
        Path f = tempDir.resolve("note.txt");
        Files.writeString(f, "hello world");
        assertEquals("hello world", parser.parseText(f, "txt"));
    }
}
