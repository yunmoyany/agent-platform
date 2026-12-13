package com.agent.platform.service;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Structure-aware text chunker for RAG:
 *   1. Normalizes line endings
 *   2. Splits by Markdown heading / paragraph boundaries
 *   3. Packs paragraphs into target chunkSize with tail overlap preservation across boundaries
 *   4. Uses sliding-window split with overlap for oversized single paragraphs
 */
@Component
public class TextChunker {

    public List<String> chunk(String rawText, int chunkSize, int chunkOverlap) {
        if (rawText == null || rawText.isBlank()) {
            return List.of();
        }
        int targetSize = Math.max(100, chunkSize);
        int overlap = Math.max(0, Math.min(chunkOverlap, targetSize / 2));

        String normalized = rawText.replace("\r\n", "\n").replace("\r", "\n").trim();
        // Split on blank lines OR before markdown headings (#, ##, ###)
        String[] blocks = normalized.split("\\n\\s*\\n|(?=\\n#{1,4}\\s+)");

        List<String> chunks = new ArrayList<>();
        StringBuilder current = new StringBuilder();

        for (String block : blocks) {
            String trimmed = block.trim();
            if (trimmed.isEmpty()) continue;

            if (trimmed.length() > targetSize) {
                if (!current.isEmpty()) {
                    chunks.add(current.toString().trim());
                    current.setLength(0);
                }
                int step = Math.max(1, targetSize - overlap);
                for (int i = 0; i < trimmed.length(); i += step) {
                    int end = Math.min(trimmed.length(), i + targetSize);
                    String slice = trimmed.substring(i, end).trim();
                    if (!slice.isEmpty()) {
                        chunks.add(slice);
                    }
                    if (end >= trimmed.length()) break;
                }
                continue;
            }

            if (!current.isEmpty() && current.length() + trimmed.length() + 2 > targetSize) {
                String completed = current.toString().trim();
                chunks.add(completed);
                current.setLength(0);
                // Carry tail overlap from previous chunk for cross-boundary continuity
                if (overlap > 0 && completed.length() > overlap) {
                    current.append(completed.substring(completed.length() - overlap)).append("\n");
                }
            }
            if (!current.isEmpty() && current.charAt(current.length() - 1) != '\n') {
                current.append("\n\n");
            }
            current.append(trimmed);
        }

        if (!current.isEmpty()) {
            String last = current.toString().trim();
            if (!last.isEmpty()) {
                chunks.add(last);
            }
        }
        return chunks;
    }
}
