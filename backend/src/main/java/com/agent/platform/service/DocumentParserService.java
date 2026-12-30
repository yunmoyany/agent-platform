package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
import lombok.extern.slf4j.Slf4j;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.xwpf.extractor.XWPFWordExtractor;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

/**
 * Multi-format document text extractor supporting .txt, .md, .pdf (Apache PDFBox 3), and .docx (Apache POI 5).
 *
 * Resource guards:
 *   - Magic-byte sniffing prevents extension spoofing
 *   - PDF page count and total extracted text length are capped to defend against bombs / OOM
 *   - All parsers use try-with-resources to close underlying resources
 *   - Parser-level parsing failures are converted to a friendly sanitized BusinessException; raw
 *     parser messages (which may carry server temp paths, internal URLs or stack details) are logged
 *     server-side only and never echoed to the frontend / LLM
 */
@Slf4j
@Service
public class DocumentParserService {

    private static final Set<String> SUPPORTED = Set.of("txt", "md", "pdf", "docx");

    private static final int MAX_PDF_PAGES = 300;
    private static final long MAX_EXTRACTED_CHARS = 5_000_000L;
    private static final int MAGIC_HEADER_BYTES = 8;
    private static final char BOM = '\uFEFF';

    public String extractExtension(String filename) {
        if (filename == null || !filename.contains(".")) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "文件缺少扩展名，仅支持 txt / md / pdf / docx");
        }
        String ext = filename.substring(filename.lastIndexOf('.') + 1).toLowerCase();
        if (!SUPPORTED.contains(ext)) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "不支持的文件格式: ." + ext + "（仅支持 txt / md / pdf / docx）");
        }
        return ext;
    }

    public String sanitizeFilename(String rawFilename) {
        if (rawFilename == null || rawFilename.isBlank()) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "文件名不能为空");
        }
        // Strip path traversal characters (/, \, ..)
        String base = Path.of(rawFilename.replace("\\", "/")).getFileName().toString();
        base = base.replaceAll("[\\r\\n\\t]", "").trim();
        if (base.isEmpty() || base.contains("..")) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "非法文件名");
        }
        return base;
    }

    public String parseText(Path filePath, String fileType) throws IOException {
        String ext = fileType == null ? "" : fileType.toLowerCase();
        byte[] magic = readMagicHeader(filePath);
        validateMagic(ext, magic);

        return switch (ext) {
            case "txt", "md" -> capLength(stripBom(Files.readString(filePath, StandardCharsets.UTF_8)));
            case "pdf" -> parsePdf(filePath);
            case "docx" -> parseDocx(filePath);
            default -> throw new BusinessException(ErrorCode.BAD_REQUEST, "不支持的文件格式: " + fileType);
        };
    }

    private byte[] readMagicHeader(Path filePath) throws IOException {
        try (InputStream in = Files.newInputStream(filePath)) {
            byte[] head = new byte[MAGIC_HEADER_BYTES];
            int read = in.read(head);
            if (read <= 0) {
                throw new BusinessException(ErrorCode.BAD_REQUEST, "文件内容为空，无法解析");
            }
            if (read < head.length) {
                byte[] trimmed = new byte[read];
                System.arraycopy(head, 0, trimmed, 0, read);
                return trimmed;
            }
            return head;
        }
    }

    private void validateMagic(String ext, byte[] magic) {
        String head = new String(magic, StandardCharsets.ISO_8859_1);
        switch (ext) {
            case "pdf" -> {
                if (!head.startsWith("%PDF-")) {
                    throw new BusinessException(ErrorCode.BAD_REQUEST, "PDF 文件魔数校验失败：文件内容与 .pdf 扩展名不符");
                }
            }
            case "docx" -> {
                // DOCX is a ZIP archive: local file header starts with "PK" (0x50 0x4B)
                if (magic.length < 2 || magic[0] != 0x50 || magic[1] != 0x4B) {
                    throw new BusinessException(ErrorCode.BAD_REQUEST, "DOCX 文件魔数校验失败：文件内容与 .docx 扩展名不符（非 ZIP 容器）");
                }
            }
            default -> {
                // txt / md: no magic requirement
            }
        }
    }

    private String parsePdf(Path filePath) throws IOException {
        try (PDDocument doc = Loader.loadPDF(filePath.toFile())) {
            int pages = doc.getNumberOfPages();
            if (pages > MAX_PDF_PAGES) {
                throw new BusinessException(ErrorCode.BAD_REQUEST,
                        "PDF 页数超出上限（" + pages + " > " + MAX_PDF_PAGES + "），请拆分后上传");
            }
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            return capLength(stripper.getText(doc));
        } catch (BusinessException be) {
            throw be;
        } catch (Exception e) {
            // Encrypted password, truncated/corrupt body, malformed trailer etc. Log the raw detail
            // server-side only; return a fixed sanitized message without paths or stack text.
            log.warn("PDF parse failed for {}: {}", filePath.getFileName(), e.toString());
            throw new BusinessException(ErrorCode.BAD_REQUEST,
                    "文件解析失败：文件可能已损坏、加密或不是有效的 PDF，请检查后重试");
        }
    }

    private String parseDocx(Path filePath) throws IOException {
        try (InputStream in = Files.newInputStream(filePath);
             XWPFDocument doc = new XWPFDocument(in);
             XWPFWordExtractor extractor = new XWPFWordExtractor(doc)) {
            return capLength(extractor.getText());
        } catch (BusinessException be) {
            throw be;
        } catch (Exception e) {
            log.warn("DOCX parse failed for {}: {}", filePath.getFileName(), e.toString());
            throw new BusinessException(ErrorCode.BAD_REQUEST,
                    "文件解析失败：文件可能已损坏或不是有效的 Word 文档，请检查后重试");
        }
    }

    private String capLength(String text) {
        if (text != null && text.length() > MAX_EXTRACTED_CHARS) {
            throw new BusinessException(ErrorCode.BAD_REQUEST,
                    "文档解析文本超出上限（" + text.length() + " > " + MAX_EXTRACTED_CHARS + " 字符），请拆分后上传");
        }
        return text == null ? "" : text;
    }

    private static String stripBom(String text) {
        return text != null && text.startsWith(String.valueOf(BOM)) ? text.substring(1) : text;
    }
}
