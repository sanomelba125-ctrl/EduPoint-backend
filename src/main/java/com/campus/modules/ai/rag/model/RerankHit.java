package com.campus.modules.ai.rag.model;

/**
 * Cross-Encoder 重排序单条命中结果
 */
public record RerankHit(
        int index,
        double relevanceScore
) {
}
