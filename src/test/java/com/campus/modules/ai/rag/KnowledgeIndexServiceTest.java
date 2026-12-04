package com.campus.modules.ai.rag;

import com.campus.modules.ai.config.AiRagConfig;
import com.campus.modules.ai.entity.QaKnowledgeChunk;
import com.campus.modules.ai.rag.client.EmbeddingClient;
import com.campus.modules.ai.rag.model.RagSyncSummary;
import com.campus.modules.ai.rag.model.TextChunk;
import com.campus.modules.ai.rag.store.KnowledgeVectorStore;
import com.campus.modules.system.entity.QaKnowledge;
import com.campus.modules.system.mapper.QaKnowledgeMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DisplayName("Day 2: KnowledgeIndexService 增量同步与全量重建测试")
class KnowledgeIndexServiceTest {

    private QaKnowledgeMapper qaKnowledgeMapper;
    private DocumentChunker chunker;
    private EmbeddingClient embeddingClient;
    private KnowledgeVectorStore vectorStore;
    private AiRagConfig ragConfig;
    private KnowledgeIndexServiceImpl indexService;

    @BeforeEach
    void setUp() {
        qaKnowledgeMapper = mock(QaKnowledgeMapper.class);
        chunker = new DocumentChunker();
        embeddingClient = mock(EmbeddingClient.class);
        vectorStore = mock(KnowledgeVectorStore.class);
        ragConfig = new AiRagConfig();

        indexService = new KnowledgeIndexServiceImpl(
                qaKnowledgeMapper, chunker, embeddingClient, vectorStore, ragConfig);
    }

    @Test
    @DisplayName("增量跳过未变更条目，内容 hash 不变时不重复请求 Embedding")
    void testIncrementalSkipUnchangedKnowledge() {
        QaKnowledge item = buildKnowledge(1L, "如何获取积分？", "参加活动并扫码打卡即可获取积分。");
        List<TextChunk> expectedChunks = chunker.chunk(
                item.getQuestion(), item.getAnswer(), item.getKeywords(), 400, 60);

        when(embeddingClient.isAvailable()).thenReturn(true);
        when(embeddingClient.getModelName()).thenReturn("BAAI/bge-m3");
        when(vectorStore.findChunksByKnowledgeId(1L)).thenReturn(List.of(
                QaKnowledgeChunk.builder()
                        .id(100L)
                        .knowledgeId(1L)
                        .chunkIndex(0)
                        .category("SCORE")
                        .title(item.getQuestion())
                        .content(expectedChunks.get(0).content())
                        .contentHash(expectedChunks.get(0).contentHash())
                        .embeddingModel("BAAI/bge-m3")
                        .embeddingJson("[0.6,0.8]")
                        .status(1)
                        .build()
        ));

        int count = indexService.syncKnowledge(item);
        assertEquals(1, count);
        verify(embeddingClient, never()).embedBatch(anyList());
        verify(vectorStore, never()).replaceChunks(any(), anyList());
    }

    @Test
    @DisplayName("forceReembed=true 强制重新向量化，并清理失效条目孤儿分块")
    void testForceRebuildAndOrphanCleanup() {
        QaKnowledge item = buildKnowledge(2L, "如何退回积分？", "联系管理员取消未发放订单后自动退回。");
        when(qaKnowledgeMapper.selectList(any())).thenReturn(List.of(item));
        when(embeddingClient.isAvailable()).thenReturn(true);
        when(embeddingClient.getModelName()).thenReturn("BAAI/bge-m3");
        when(embeddingClient.embedBatch(anyList())).thenReturn(List.<float[]>of(new float[]{0.6f, 0.8f}));

        RagSyncSummary summary = indexService.rebuildAllIndexes(true);
        assertEquals(1, summary.totalKnowledge());
        assertEquals(1, summary.indexedKnowledge());
        assertEquals(0, summary.skippedKnowledge());
        assertEquals(1, summary.totalChunks());
        assertEquals(1, summary.embeddedChunks());

        verify(vectorStore).replaceChunks(eq(2L), anyList());
        verify(vectorStore).deleteAllExceptKnowledgeIds(argThat(ids -> ids.contains(2L) && ids.size() == 1));
    }

    @Test
    @DisplayName("停用或逻辑删除的知识条目自动删除分块索引")
    void testDisabledOrDeletedKnowledgeRemovesIndex() {
        QaKnowledge disabled = buildKnowledge(3L, "停用条目", "正文");
        disabled.setStatus(0);

        int count = indexService.syncKnowledge(disabled);
        assertEquals(0, count);
        verify(vectorStore).deleteByKnowledgeId(3L);
    }

    private QaKnowledge buildKnowledge(Long id, String question, String answer) {
        QaKnowledge q = new QaKnowledge();
        q.setId(id);
        q.setCategory("SCORE");
        q.setQuestion(question);
        q.setAnswer(answer);
        q.setKeywords("积分,打卡");
        q.setStatus(1);
        q.setDeleted(0);
        return q;
    }
}
