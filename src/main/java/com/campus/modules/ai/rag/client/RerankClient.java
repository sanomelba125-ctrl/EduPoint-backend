package com.campus.modules.ai.rag.client;

import com.campus.modules.ai.rag.model.RerankHit;

import java.util.List;

/**
 * Cross-Encoder 重排序客户端抽象
 */
public interface RerankClient {

    boolean isAvailable();

    List<RerankHit> rerank(String query, List<String> documents, int topN);
}
