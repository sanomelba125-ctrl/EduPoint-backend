package com.campus.modules.ai.rag.store;

import com.campus.modules.ai.config.AiRagConfig;
import com.campus.modules.ai.entity.QaKnowledgeChunk;
import com.campus.modules.ai.mapper.QaKnowledgeChunkMapper;
import com.campus.modules.ai.rag.VectorMath;
import com.campus.modules.ai.rag.model.RagChunkCandidate;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@DisplayName("Day 2: MysqlCaffeineVectorStore 本地向量缓存与全文降级测试")
class MysqlCaffeineVectorStoreTest {

    private QaKnowledgeChunkMapper chunkMapper;
    private MysqlCaffeineVectorStore vectorStore;

    @BeforeEach
    void setUp() {
        chunkMapper = mock(QaKnowledgeChunkMapper.class);
        AiRagConfig config = new AiRagConfig();
        vectorStore = new MysqlCaffeineVectorStore(chunkMapper, config);
    }

    @Test
    @DisplayName("Caffeine 缓存命中、分类过滤、余弦降序与 replaceChunks 自动失效")
    void testVectorCacheCategoryFilterAndInvalidation() {
        QaKnowledgeChunk c1 = QaKnowledgeChunk.builder()
                .id(11L)
                .knowledgeId(1L)
                .chunkIndex(0)
                .category("ACTIVITY")
                .title("如何现场扫码打卡")
                .content("开启手机定位后扫描大屏二维码。")
                .embeddingJson(VectorMath.toJson(new float[]{1.0f, 0.0f}))
                .status(1)
                .build();

        QaKnowledgeChunk c2 = QaKnowledgeChunk.builder()
                .id(12L)
                .knowledgeId(2L)
                .chunkIndex(0)
                .category("GIFT")
                .title("礼品提货码")
                .content("凭提货码到学工服务台核销。")
                .embeddingJson(VectorMath.toJson(new float[]{0.8f, 0.6f}))
                .status(1)
                .build();

        when(chunkMapper.selectList(any())).thenReturn(List.of(c1, c2));

        float[] queryVec = VectorMath.normalize(new float[]{1.0f, 0.0f});
        List<RagChunkCandidate> allHits = vectorStore.searchVector(queryVec, null, 5);
        assertEquals(2, allHits.size());
        assertEquals(11L, allHits.get(0).chunkId());
        assertEquals(1.0, allHits.get(0).vectorScore(), 1e-5);
        assertEquals(0.8, allHits.get(1).vectorScore(), 1e-5);

        // 第二次带分类过滤查询应直接命中 Caffeine 缓存，不再访问 DB
        List<RagChunkCandidate> giftHits = vectorStore.searchVector(queryVec, "GIFT", 5);
        assertEquals(1, giftHits.size());
        assertEquals(12L, giftHits.get(0).chunkId());
        verify(chunkMapper, times(1)).selectList(any());

        // replaceChunks 后缓存失效，再次检索会重新加载 DB
        vectorStore.replaceChunks(1L, List.of(c1));
        vectorStore.searchVector(queryVec, null, 5);
        verify(chunkMapper, times(2)).selectList(any());
    }

    @Test
    @DisplayName("MySQL 全文检索抛异常时自动降级到内存双字词元匹配")
    void testSparseFallbackToInMemoryBigrams() {
        QaKnowledgeChunk c1 = QaKnowledgeChunk.builder()
                .id(21L)
                .knowledgeId(3L)
                .chunkIndex(0)
                .category("ACTIVITY")
                .title("候补队列递补说明")
                .content("活动名额满员后可进入候补排队。")
                .embeddingJson(VectorMath.toJson(new float[]{1.0f, 0.0f}))
                .status(1)
                .build();

        when(chunkMapper.selectList(any())).thenReturn(List.of(c1));
        when(chunkMapper.searchFullText(anyString(), any(), anyInt()))
                .thenThrow(new RuntimeException("FULLTEXT parser unavailable"));

        List<RagChunkCandidate> hits = vectorStore.searchSparse("候补排队", null, 5);
        assertEquals(1, hits.size());
        assertEquals(21L, hits.get(0).chunkId());
        assertTrue(hits.get(0).sparseScore() > 0.0);
    }
}
