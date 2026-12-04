package com.campus.modules.ai.rag.client;

import com.campus.modules.ai.config.AiRagConfig;
import com.campus.modules.ai.metrics.AiMetricsCollector;
import com.campus.modules.ai.rag.VectorMath;
import com.campus.modules.ai.rag.model.RerankHit;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

@DisplayName("Day 2: Embedding 与 Rerank HTTP 客户端测试")
class RagHttpClientsTest {

    private AiRagConfig ragConfig;
    private HttpClient httpClient;
    private SimpleMeterRegistry meterRegistry;
    private AiMetricsCollector metricsCollector;

    @BeforeEach
    void setUp() {
        ragConfig = new AiRagConfig();
        ragConfig.getEmbedding().setApiKey("test-key");
        ragConfig.getRerank().setApiKey("test-key");
        httpClient = mock(HttpClient.class);
        meterRegistry = new SimpleMeterRegistry();
        metricsCollector = new AiMetricsCollector(meterRegistry);
    }

    @Test
    @DisplayName("EmbeddingClient: 按 index 排序、执行 L2 归一化并支持超 16 条分批请求")
    @SuppressWarnings("unchecked")
    void testEmbeddingBatchSortingNormalizationAndChunking() throws Exception {
        HttpResponse<String> batch1Resp = mock(HttpResponse.class);
        when(batch1Resp.statusCode()).thenReturn(200);
        when(batch1Resp.body()).thenReturn("""
                {
                  "data": [
                    {"index": 1, "embedding": [0.0, 4.0]},
                    {"index": 0, "embedding": [3.0, 4.0]}
                  ]
                }
                """);

        HttpResponse<String> batch2Resp = mock(HttpResponse.class);
        when(batch2Resp.statusCode()).thenReturn(200);
        when(batch2Resp.body()).thenReturn("""
                {
                  "data": [
                    {"index": 0, "embedding": [5.0, 12.0]}
                  ]
                }
                """);

        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(batch1Resp, batch2Resp);

        OpenAiCompatibleEmbeddingClient client =
                new OpenAiCompatibleEmbeddingClient(ragConfig, metricsCollector, httpClient);

        List<String> inputs = new ArrayList<>();
        for (int i = 0; i < 17; i++) {
            inputs.add("doc-" + i);
        }

        List<float[]> vectors = client.embedBatch(inputs);
        assertEquals(17, vectors.size());
        assertNotNull(vectors.get(0));
        assertNotNull(vectors.get(1));
        assertNotNull(vectors.get(16));
        assertEquals(1.0, VectorMath.dotProduct(vectors.get(0), vectors.get(0)), 1e-5);
        assertEquals(0.6f, vectors.get(0)[0], 1e-5f);
        assertEquals(0.8f, vectors.get(0)[1], 1e-5f);
        assertEquals(1.0f, vectors.get(1)[1], 1e-5f);

        verify(httpClient, times(2)).send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
        assertEquals(2L, meterRegistry.find("campus.ai.rag.stage.duration")
                .tag("stage", "embed").tag("status", "success").timer().count());
    }

    @Test
    @DisplayName("EmbeddingClient: 接口返回非 200 时安全返回 null 并记录失败指标")
    @SuppressWarnings("unchecked")
    void testEmbeddingHttpFailureGraceful() throws Exception {
        HttpResponse<String> errResp = mock(HttpResponse.class);
        when(errResp.statusCode()).thenReturn(429);
        when(errResp.body()).thenReturn("{\"error\":\"rate_limited\"}");
        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenReturn(errResp);

        OpenAiCompatibleEmbeddingClient client =
                new OpenAiCompatibleEmbeddingClient(ragConfig, metricsCollector, httpClient);

        assertNull(client.embed("积分怎么算"));
        assertEquals(1L, meterRegistry.find("campus.ai.rag.stage.duration")
                .tag("stage", "embed").tag("status", "failure").timer().count());
    }

    @Test
    @DisplayName("RerankClient: 正确按 relevance_score 降序排序，异常时返回空列表降级")
    @SuppressWarnings("unchecked")
    void testRerankSortingAndFailureFallback() throws Exception {
        HttpResponse<String> okResp = mock(HttpResponse.class);
        when(okResp.statusCode()).thenReturn(200);
        when(okResp.body()).thenReturn("""
                {
                  "results": [
                    {"index": 1, "relevance_score": 0.41},
                    {"index": 0, "relevance_score": 0.96},
                    {"index": 5, "relevance_score": 0.99}
                  ]
                }
                """);

        HttpResponse<String> failResp = mock(HttpResponse.class);
        when(failResp.statusCode()).thenReturn(502);
        when(failResp.body()).thenReturn("bad gateway");

        when(httpClient.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(okResp, failResp);

        SiliconFlowRerankClient client = new SiliconFlowRerankClient(ragConfig, metricsCollector, httpClient);
        List<RerankHit> hits = client.rerank("如何打卡", List.of("doc0", "doc1"), 3);

        assertEquals(2, hits.size(), "越界 index=5 应被安全过滤");
        assertEquals(0, hits.get(0).index());
        assertEquals(0.96, hits.get(0).relevanceScore(), 1e-6);
        assertEquals(1, hits.get(1).index());

        List<RerankHit> degraded = client.rerank("如何打卡", List.of("doc0", "doc1"), 3);
        assertTrue(degraded.isEmpty(), "HTTP 502 时返回空列表以便回退 RRF");
    }
}
