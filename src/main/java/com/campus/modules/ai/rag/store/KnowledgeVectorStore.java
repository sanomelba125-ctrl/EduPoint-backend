package com.campus.modules.ai.rag.store;

import com.campus.modules.ai.entity.QaKnowledgeChunk;
import com.campus.modules.ai.rag.model.RagChunkCandidate;

import java.util.Collection;
import java.util.List;

/**
 * 知识库向量与全文检索存储抽象（当前为 MySQL + Caffeine 本地向量索引，后续可无缝切换 Milvus / pgvector）
 */
public interface KnowledgeVectorStore {

    void replaceChunks(Long knowledgeId, List<QaKnowledgeChunk> chunks);

    void deleteByKnowledgeId(Long knowledgeId);

    void deleteAllExceptKnowledgeIds(Collection<Long> activeKnowledgeIds);

    void updateStatusByKnowledgeId(Long knowledgeId, int status);

    List<QaKnowledgeChunk> findChunksByKnowledgeId(Long knowledgeId);

    List<RagChunkCandidate> searchVector(float[] normalizedQueryVector, String category, int topK);

    List<RagChunkCandidate> searchSparse(String query, String category, int topK);

    long countActiveChunks();

    void invalidateCache();
}
