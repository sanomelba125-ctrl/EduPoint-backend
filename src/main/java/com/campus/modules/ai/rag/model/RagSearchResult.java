package com.campus.modules.ai.rag.model;

import java.util.List;

/**
 * Hybrid RAG 检索完整结果（包含查询改写、命中片段、拒答状态与可观测元信息）
 */
public record RagSearchResult(
        String originalQuery,
        String rewrittenQuery,
        List<RagChunkCandidate> hits,
        boolean refused,
        double topScore,
        boolean degraded,
        String strategy,
        long latencyMs
) {

    public boolean hasHits() {
        return hits != null && !hits.isEmpty();
    }

    public static RagSearchResult empty(
            String originalQuery,
            String rewrittenQuery,
            boolean refused,
            boolean degraded,
            String strategy,
            long latencyMs) {
        return new RagSearchResult(
                originalQuery,
                rewrittenQuery,
                List.of(),
                refused,
                0.0,
                degraded,
                strategy,
                latencyMs
        );
    }
}
