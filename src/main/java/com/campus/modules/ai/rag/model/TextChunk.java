package com.campus.modules.ai.rag.model;

/**
 * 文档切片结果
 */
public record TextChunk(
        int chunkIndex,
        String heading,
        String content,
        String contentHash
) {
}
