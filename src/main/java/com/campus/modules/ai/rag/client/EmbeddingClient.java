package com.campus.modules.ai.rag.client;

import java.util.List;

/**
 * 向量嵌入客户端抽象（兼容 OpenAI / SiliconFlow /v1/embeddings）
 */
public interface EmbeddingClient {

    boolean isAvailable();

    String getModelName();

    float[] embed(String text);

    List<float[]> embedBatch(List<String> texts);
}
