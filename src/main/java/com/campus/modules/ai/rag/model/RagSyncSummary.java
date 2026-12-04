package com.campus.modules.ai.rag.model;

/**
 * 知识库全量/增量向量索引同步汇总结果
 */
public record RagSyncSummary(
        int totalKnowledge,
        int indexedKnowledge,
        int totalChunks,
        int embeddedChunks,
        int skippedKnowledge,
        long costMs
) {
}
