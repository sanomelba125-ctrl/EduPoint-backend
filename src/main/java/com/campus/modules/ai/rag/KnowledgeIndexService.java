package com.campus.modules.ai.rag;

import com.campus.modules.ai.rag.model.RagSyncSummary;
import com.campus.modules.system.entity.QaKnowledge;

/**
 * 知识库分块与向量索引同步服务
 */
public interface KnowledgeIndexService {

    /**
     * 同步单条知识库记录的分块与向量索引（按内容摘要跳过未变更记录）
     *
     * @return 当前知识条目的分块数量
     */
    int syncKnowledge(QaKnowledge knowledge);

    /**
     * 异步同步单条知识库记录
     */
    void syncKnowledgeAsync(QaKnowledge knowledge);

    /**
     * 删除指定知识条目的分块索引
     */
    void deleteKnowledgeIndex(Long knowledgeId);

    /**
     * 同步更新指定知识条目的分块启用状态
     */
    void updateKnowledgeStatus(Long knowledgeId, Integer status);

    /**
     * 全量重建或增量校验所有启用中的知识库索引
     */
    RagSyncSummary rebuildAllIndexes(boolean forceReembed);

    /**
     * 获取当前活跃分块总数
     */
    long getActiveChunkCount();
}
