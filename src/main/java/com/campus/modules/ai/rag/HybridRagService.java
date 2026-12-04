package com.campus.modules.ai.rag;

import com.campus.modules.ai.rag.model.RagSearchResult;
import com.campus.modules.ai.service.ConversationMemoryContext;
import org.springframework.lang.Nullable;

/**
 * Hybrid RAG 混合检索与精排引擎服务接口
 */
public interface HybridRagService {

    boolean isAvailable();

    RagSearchResult retrieve(String query, @Nullable String category, @Nullable ConversationMemoryContext memory);
}
