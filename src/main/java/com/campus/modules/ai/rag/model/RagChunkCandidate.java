package com.campus.modules.ai.rag.model;

/**
 * Hybrid RAG 检索候选分块（承载多路召回、RRF 融合与精排得分）
 */
public record RagChunkCandidate(
        Long chunkId,
        Long knowledgeId,
        int chunkIndex,
        String category,
        String title,
        String heading,
        String content,
        double vectorScore,
        double sparseScore,
        double rrfScore,
        Double rerankScore
) {

    public double effectiveScore() {
        return rerankScore != null ? rerankScore : rrfScore;
    }

    public RagChunkCandidate withRerankScore(double score) {
        return new RagChunkCandidate(
                chunkId,
                knowledgeId,
                chunkIndex,
                category,
                title,
                heading,
                content,
                vectorScore,
                sparseScore,
                rrfScore,
                score
        );
    }
}
