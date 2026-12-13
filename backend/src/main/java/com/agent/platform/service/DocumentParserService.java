package com.agent.platform.service;

import com.agent.platform.common.BusinessException;
import com.agent.platform.common.ErrorCode;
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
 */
@Service
public class DocumentParserService {

    private static final Set<String> SUPPORTED = Set.of("txt", "md", "pdf", "docx");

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
        return switch (fileType.toLowerCase()) {
            case "txt", "md" -> Files.readString(filePath, StandardCharsets.UTF_8);
            case "pdf" -> parsePdf(filePath);
            case "docx" -> parseDocx(filePath);
            default -> throw new BusinessException(ErrorCode.BAD_REQUEST, "不支持的文件格式: " + fileType);
        };
    }

    private String parsePdf(Path filePath) throws IOException {
        try (PDDocument doc = Loader.loadPDF(filePath.toFile())) {
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setSortByPosition(true);
            return stripper.getText(doc);
        }
    }

    private String parseDocx(Path filePath) throws IOException {
        try (InputStream in = Files.newInputStream(filePath);
             XWPFDocument doc = new XWPFDocument(in);
             XWPFWordExtractor extractor = new XWPFWordExtractor(doc)) {
            return extractor.getText();
        }
    }
}
