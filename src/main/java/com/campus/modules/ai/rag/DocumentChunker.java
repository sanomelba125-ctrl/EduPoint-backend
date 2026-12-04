package com.campus.modules.ai.rag;

import com.campus.modules.ai.rag.model.TextChunk;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 知识文档切片器（Markdown 标题感知 + 中文标点递归切分 + 滑动重叠）
 */
@Component
public class DocumentChunker {

    private static final Pattern HEADING_PATTERN = Pattern.compile("^#{1,6}\\s+(.+)$");
    private static final List<String> SEPARATORS = List.of("\n\n", "\n", "。", "！", "？", "；", ". ", " ", "");

    public List<TextChunk> chunk(String title, String content, String keywords, int chunkSize, int chunkOverlap) {
        if (!StringUtils.hasText(content)) {
            return List.of();
        }
        String normalized = content.replace("\r\n", "\n").replace("\r", "\n").trim();
        if (!StringUtils.hasText(normalized)) {
            return List.of();
        }

        int effectiveSize = Math.max(80, chunkSize);
        int effectiveOverlap = Math.max(0, Math.min(chunkOverlap, effectiveSize / 2));

        List<Section> sections = splitByMarkdownHeadings(normalized);
        List<TextChunk> chunks = new ArrayList<>();
        int index = 0;

        for (Section section : sections) {
            List<String> pieces = recursiveSplit(section.body(), effectiveSize, 0);
            List<String> merged = mergeWithOverlap(pieces, effectiveSize, effectiveOverlap);
            for (String piece : merged) {
                if (!StringUtils.hasText(piece)) {
                    continue;
                }
                String trimmedPiece = piece.trim();
                String hashSource = safe(title) + "\n" + safe(section.heading()) + "\n" + safe(keywords) + "\n" + trimmedPiece;
                chunks.add(new TextChunk(
                        index++,
                        section.heading(),
                        trimmedPiece,
                        VectorMath.sha256Hex(hashSource)
                ));
            }
        }
        return chunks;
    }

    public String buildEmbeddingInput(String title, String heading, String keywords, String chunkContent) {
        StringBuilder sb = new StringBuilder();
        if (StringUtils.hasText(title)) {
            sb.append("标题：").append(title.trim());
        }
        if (StringUtils.hasText(heading)) {
            if (!sb.isEmpty()) {
                sb.append('\n');
            }
            sb.append("小节：").append(heading.trim());
        }
        if (StringUtils.hasText(keywords)) {
            if (!sb.isEmpty()) {
                sb.append('\n');
            }
            sb.append("关键词：").append(keywords.trim());
        }
        if (StringUtils.hasText(chunkContent)) {
            if (!sb.isEmpty()) {
                sb.append('\n');
            }
            sb.append("内容：").append(chunkContent.trim());
        }
        return sb.toString();
    }

    private List<Section> splitByMarkdownHeadings(String text) {
        String[] lines = text.split("\n", -1);
        List<Section> sections = new ArrayList<>();
        String currentHeading = null;
        StringBuilder buffer = new StringBuilder();

        for (String line : lines) {
            Matcher matcher = HEADING_PATTERN.matcher(line.trim());
            if (matcher.matches()) {
                if (StringUtils.hasText(buffer.toString())) {
                    sections.add(new Section(currentHeading, buffer.toString().trim()));
                    buffer.setLength(0);
                }
                currentHeading = matcher.group(1).trim();
            } else {
                if (!buffer.isEmpty()) {
                    buffer.append('\n');
                }
                buffer.append(line);
            }
        }
        if (StringUtils.hasText(buffer.toString())) {
            sections.add(new Section(currentHeading, buffer.toString().trim()));
        } else if (sections.isEmpty() && StringUtils.hasText(currentHeading)) {
            sections.add(new Section(currentHeading, currentHeading));
        }
        return sections;
    }

    private List<String> recursiveSplit(String text, int maxSize, int separatorIdx) {
        String trimmed = text != null ? text.trim() : "";
        if (trimmed.isEmpty()) {
            return List.of();
        }
        if (trimmed.length() <= maxSize || separatorIdx >= SEPARATORS.size() - 1) {
            if (trimmed.length() <= maxSize) {
                return List.of(trimmed);
            }
            return hardSlice(trimmed, maxSize);
        }

        String sep = SEPARATORS.get(separatorIdx);
        List<String> atomicParts = splitPreservingSeparator(trimmed, sep);
        if (atomicParts.size() <= 1) {
            return recursiveSplit(trimmed, maxSize, separatorIdx + 1);
        }

        List<String> result = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String part : atomicParts) {
            if (part.length() > maxSize) {
                if (!current.isEmpty()) {
                    result.add(current.toString().trim());
                    current.setLength(0);
                }
                result.addAll(recursiveSplit(part, maxSize, separatorIdx + 1));
                continue;
            }
            if (current.length() + part.length() <= maxSize) {
                current.append(part);
            } else {
                if (!current.isEmpty()) {
                    result.add(current.toString().trim());
                    current.setLength(0);
                }
                current.append(part);
            }
        }
        if (!current.isEmpty()) {
            result.add(current.toString().trim());
        }
        return result;
    }

    private List<String> splitPreservingSeparator(String text, String sep) {
        List<String> parts = new ArrayList<>();
        int start = 0;
        int sepLen = sep.length();
        while (start < text.length()) {
            int pos = text.indexOf(sep, start);
            if (pos < 0) {
                String tail = text.substring(start);
                if (StringUtils.hasText(tail)) {
                    parts.add(tail);
                }
                break;
            }
            int end = pos + sepLen;
            String segment = text.substring(start, end);
            if (StringUtils.hasText(segment)) {
                parts.add(segment);
            }
            start = end;
        }
        return parts;
    }

    private List<String> hardSlice(String text, int maxSize) {
        List<String> slices = new ArrayList<>();
        for (int i = 0; i < text.length(); i += maxSize) {
            slices.add(text.substring(i, Math.min(i + maxSize, text.length())));
        }
        return slices;
    }

    private List<String> mergeWithOverlap(List<String> pieces, int maxSize, int overlap) {
        if (pieces.isEmpty()) {
            return List.of();
        }
        if (pieces.size() == 1 || overlap <= 0) {
            return pieces;
        }
        List<String> out = new ArrayList<>(pieces.size());
        out.add(pieces.get(0));
        for (int i = 1; i < pieces.size(); i++) {
            String prev = out.get(out.size() - 1);
            String cur = pieces.get(i);
            int takeOverlap = Math.min(overlap, prev.length());
            int availableHead = Math.max(0, maxSize - cur.length() - 1);
            int actualOverlap = Math.min(takeOverlap, availableHead);
            if (actualOverlap > 0) {
                String tail = prev.substring(prev.length() - actualOverlap).trim();
                if (!tail.isEmpty() && !cur.startsWith(tail)) {
                    out.add(tail + " " + cur);
                    continue;
                }
            }
            out.add(cur);
        }
        return out;
    }

    private String safe(String value) {
        return value != null ? value.trim() : "";
    }

    private record Section(String heading, String body) {
    }
}
