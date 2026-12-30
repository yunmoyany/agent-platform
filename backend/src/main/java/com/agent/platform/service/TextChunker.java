package com.agent.platform.service;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;

/**
 * Structure-aware text chunker for RAG:
 *   1. Normalizes line endings and strips a leading UTF-8 BOM
 *   2. Splits by Markdown heading / paragraph boundaries
 *   3. Packs paragraphs into target chunkSize with tail overlap preservation across boundaries
 *   4. Uses sliding-window split with overlap for oversized single paragraphs
 *
 * Defensive guards:
 *   - chunkSize / overlap are normalized to a safe range instead of producing a zero/negative step
 *   - whitespace-only blocks are dropped; slice boundaries are code-point safe (no split surrogate pair)
 *   - block packing and sliding windows are linear over the input length
 */
@Component
public class TextChunker {

    private static final int MIN_CHUNK_SIZE = 100;
    private static final int MAX_CHUNK_SIZE = 4000;
    private static final char BOM = '\uFEFF';

    public List<String> chunk(String rawText, int chunkSize, int chunkOverlap) {
        if (rawText == null || rawText.isBlank()) {
            return List.of();
        }
        int targetSize = clampChunkSize(chunkSize);
        int overlap = clampOverlap(chunkOverlap, targetSize);

        String normalized = stripBom(rawText).replace("\r\n", "\n").replace("\r", "\n").trim();
        if (normalized.isEmpty()) {
            return List.of();
        }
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
                    end = alignCodePointBoundary(trimmed, end);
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
                    int tailStart = tailCodePointIndex(completed, overlap);
                    current.append(completed.substring(tailStart)).append("\n");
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

    /** Normalize chunk size to a sane [MIN, MAX] range; non-positive values fall back to the minimum. */
    private static int clampChunkSize(int value) {
        if (value < MIN_CHUNK_SIZE) return MIN_CHUNK_SIZE;
        if (value > MAX_CHUNK_SIZE) return MAX_CHUNK_SIZE;
        return value;
    }

    /** Overlap must be non-negative and never exceed half the target chunk size. */
    private static int clampOverlap(int value, int targetSize) {
        if (value < 0) return 0;
        return Math.min(value, targetSize / 2);
    }

    private static String stripBom(String text) {
        return text.startsWith(String.valueOf(BOM)) ? text.substring(1) : text;
    }

    /**
     * If the slice end falls between the two halves of a UTF-16 surrogate pair, include the whole
     * pair in this slice instead of emitting a lone surrogate.
     */
    private static int alignCodePointBoundary(String text, int end) {
        if (end > 0 && end < text.length()
                && Character.isHighSurrogate(text.charAt(end - 1))
                && Character.isLowSurrogate(text.charAt(end))) {
            return Math.min(text.length(), end + 1);
        }
        return end;
    }

    /** Index that starts the last {@code codePoints} code points of the completed chunk (surrogate safe). */
    private static int tailCodePointIndex(String text, int codePoints) {
        int count = Math.min(codePoints, text.codePointCount(0, text.length()));
        return text.offsetByCodePoints(text.length(), -count);
    }
}
