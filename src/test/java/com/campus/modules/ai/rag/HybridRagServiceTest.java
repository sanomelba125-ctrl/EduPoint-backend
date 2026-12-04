package com.campus.modules.ai.rag;

import com.campus.modules.ai.client.LlmClient;
import com.campus.modules.ai.client.LlmClientFactory;
import com.campus.modules.ai.client.dto.LlmChatResponse;
import com.campus.modules.ai.config.AiConfig;
import com.campus.modules.ai.config.AiRagConfig;
import com.campus.modules.ai.metrics.AiMetricsCollector;
import com.campus.modules.ai.rag.client.EmbeddingClient;
import com.campus.modules.ai.rag.client.RerankClient;
import com.campus.modules.ai.rag.model.RagChunkCandidate;
import com.campus.modules.ai.rag.model.RagSearchResult;
import com.campus.modules.ai.rag.model.RerankHit;
import com.campus.modules.ai.rag.store.KnowledgeVectorStore;
import com.campus.modules.ai.service.ConversationMemoryContext;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DisplayName("Day 2: HybridRagService RRF 融合、Rerank 精排、拒答阈值与 QueryRewriter 测试")
class HybridRagServiceTest {

    private AiRagConfig ragConfig;
    private EmbeddingClient embeddingClient;
    private RerankClient rerankClient;
    private KnowledgeVectorStore vectorStore;
    private SimpleMeterRegistry meterRegistry;
    private AiMetricsCollector metricsCollector;

    @BeforeEach
    void setUp() {
        ragConfig = new AiRagConfig();
        ragConfig.getRerank().setMinScore(0.35);
        ragConfig.getRerank().setTopN(3);

        embeddingClient = mock(EmbeddingClient.class);
        rerankClient = mock(RerankClient.class);
        vectorStore = mock(KnowledgeVectorStore.class);
        meterRegistry = new SimpleMeterRegistry();
        metricsCollector = new AiMetricsCollector(meterRegistry);
    }

    @Test
    @DisplayName("RRF 融合：双路命中的分块得分高于单路榜首")
    void testFuseRrfFormula() {
        RagChunkCandidate vecOnlyTop = candidate(1L, 0.92, 0.0);
        RagChunkCandidate dualHit = candidate(2L, 0.85, 4.2);
        RagChunkCandidate sparseOnlyTop = candidate(3L, 0.0, 6.8);

        List<RagChunkCandidate> fused = HybridRagServiceImpl.fuseRrf(
                List.of(vecOnlyTop, dualHit),
                List.of(sparseOnlyTop, dualHit),
                60,
                6
        );

        assertEquals(3, fused.size());
        assertEquals(2L, fused.get(0).chunkId(), "同时命中向量与全文的分块应排在 RRF 第一");
        assertEquals((1.0 / 62) + (1.0 / 62), fused.get(0).rrfScore(), 1e-9);
    }

    @Test
    @DisplayName("Rerank 精排重排序并记录 HYBRID_RRF_RERANK 指标")
    void testHybridRetrievalWithRerank() {
        when(embeddingClient.isAvailable()).thenReturn(true);
        when(embeddingClient.embed("打卡定位失败")).thenReturn(new float[]{1.0f, 0.0f});
        when(rerankClient.isAvailable()).thenReturn(true);

        RagChunkCandidate c1 = candidate(10L, 0.82, 0.0);
        RagChunkCandidate c2 = candidate(20L, 0.75, 5.5);
        when(vectorStore.searchVector(any(), isNull(), anyInt())).thenReturn(List.of(c1, c2));
        when(vectorStore.searchSparse(eq("打卡定位失败"), isNull(), anyInt())).thenReturn(List.of(c2));
        when(rerankClient.rerank(eq("打卡定位失败"), anyList(), eq(3)))
                .thenReturn(List.of(new RerankHit(1, 0.91), new RerankHit(0, 0.88)));

        HybridRagServiceImpl service = new HybridRagServiceImpl(
                ragConfig, embeddingClient, rerankClient, vectorStore, null, metricsCollector);

        RagSearchResult result = service.retrieve("打卡定位失败", null, null);
        assertFalse(result.refused());
        assertFalse(result.degraded());
        assertEquals("HYBRID_RRF_RERANK", result.strategy());
        assertEquals(2, result.hits().size());
        assertEquals(10L, result.hits().get(0).chunkId(), "Rerank 后索引 1（chunk 10）应升至首位");
        assertEquals(0.91, result.topScore(), 1e-6);
    }

    @Test
    @DisplayName("低相关性拒答门槛：最高 Rerank 分数 < 0.35 时触发 refused=true")
    void testLowRelevanceTriggersRefusal() {
        when(embeddingClient.isAvailable()).thenReturn(true);
        when(embeddingClient.embed("食堂今天吃什么")).thenReturn(new float[]{1.0f, 0.0f});
        when(rerankClient.isAvailable()).thenReturn(true);

        when(vectorStore.searchVector(any(), isNull(), anyInt())).thenReturn(List.of(candidate(30L, 0.45, 0.0)));
        when(vectorStore.searchSparse(anyString(), isNull(), anyInt())).thenReturn(List.of());
        when(rerankClient.rerank(anyString(), anyList(), anyInt()))
                .thenReturn(List.of(new RerankHit(0, 0.18)));

        HybridRagServiceImpl service = new HybridRagServiceImpl(
                ragConfig, embeddingClient, rerankClient, vectorStore, null, metricsCollector);

        RagSearchResult result = service.retrieve("食堂今天吃什么", null, null);
        assertTrue(result.refused());
        assertTrue(result.hits().isEmpty());
        assertEquals(0.18, result.topScore(), 1e-6);
        assertEquals(1.0, meterRegistry.find("campus.ai.rag.retrieval.total")
                .tag("outcome", "refused").counter().count());
    }

    @Test
    @DisplayName("降级容错：Embedding 不可用 + Rerank 超时失败时自动回退 SPARSE_ONLY_FALLBACK")
    void testDegradedSparseFallbackWhenClientsFail() {
        when(embeddingClient.isAvailable()).thenReturn(false);
        when(rerankClient.isAvailable()).thenReturn(true);
        when(rerankClient.rerank(anyString(), anyList(), anyInt())).thenReturn(List.of());
        when(vectorStore.searchSparse("提货码", null, 10)).thenReturn(List.of(candidate(40L, 0.0, 3.2)));

        HybridRagServiceImpl service = new HybridRagServiceImpl(
                ragConfig, embeddingClient, rerankClient, vectorStore, null, metricsCollector);

        RagSearchResult result = service.retrieve("提货码", null, null);
        assertTrue(result.degraded());
        assertFalse(result.refused());
        assertEquals("SPARSE_ONLY_FALLBACK", result.strategy());
        assertEquals(1, result.hits().size());
        assertEquals(40L, result.hits().get(0).chunkId());
    }

    @Test
    @DisplayName("QueryRewriter: 多轮追问结合上下文改写为独立检索词")
    void testQueryRewriterInHybridRag() {
        AiConfig aiConfig = new AiConfig();
        aiConfig.setModel("SenseNova-6.8-Flash-Lite");
        LlmClientFactory factory = mock(LlmClientFactory.class);
        LlmClient llmClient = mock(LlmClient.class);
        when(factory.getPrimaryClient()).thenReturn(llmClient);
        when(llmClient.isAvailable()).thenReturn(true);
        when(llmClient.chat(any())).thenReturn(LlmChatResponse.success(
                "\"礼品兑换后如何取消并退还积分\"", List.of(), "{}"));

        QueryRewriter rewriter = new QueryRewriter(aiConfig, ragConfig, factory, metricsCollector);
        ConversationMemoryContext memory = new ConversationMemoryContext(
                "",
                List.of(
                        Map.of("role", "user", "content", "礼品兑换后怎么领取？"),
                        Map.of("role", "assistant", "content", "凭提货码前往学工综合服务台核销。")
                ));

        when(embeddingClient.isAvailable()).thenReturn(false);
        when(rerankClient.isAvailable()).thenReturn(false);
        when(vectorStore.searchSparse(eq("礼品兑换后如何取消并退还积分"), isNull(), anyInt()))
                .thenReturn(List.of(candidate(50L, 0.0, 4.5)));

        HybridRagServiceImpl service = new HybridRagServiceImpl(
                ragConfig, embeddingClient, rerankClient, vectorStore, rewriter, metricsCollector);

        RagSearchResult result = service.retrieve("它能退吗？", null, memory);
        assertEquals("礼品兑换后如何取消并退还积分", result.rewrittenQuery());
        assertEquals(1, result.hits().size());
    }

    private RagChunkCandidate candidate(Long chunkId, double vecScore, double sparseScore) {
        return new RagChunkCandidate(
                chunkId,
                chunkId / 10,
                0,
                "RULE",
                "标题-" + chunkId,
                null,
                "内容-" + chunkId,
                vecScore,
                sparseScore,
                0.0,
                null
        );
    }
}
