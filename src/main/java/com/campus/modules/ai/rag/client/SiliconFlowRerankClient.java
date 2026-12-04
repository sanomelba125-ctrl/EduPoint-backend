package com.campus.modules.ai.rag.client;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.campus.modules.ai.config.AiRagConfig;
import com.campus.modules.ai.metrics.AiMetricsCollector;
import com.campus.modules.ai.rag.model.RerankHit;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * SiliconFlow Cross-Encoder 重排序客户端（BAAI/bge-reranker-v2-m3 等）
 */
@Slf4j
@Component
public class SiliconFlowRerankClient implements RerankClient {

    private final AiRagConfig aiRagConfig;
    private final AiMetricsCollector metricsCollector;
    private final HttpClient httpClient;

    @Autowired
    public SiliconFlowRerankClient(
            AiRagConfig aiRagConfig,
            @Nullable AiMetricsCollector metricsCollector) {
        this(
                aiRagConfig,
                metricsCollector,
                HttpClient.newBuilder()
                        .version(HttpClient.Version.HTTP_1_1)
                        .connectTimeout(Duration.ofSeconds(15))
                        .build()
        );
    }

    public SiliconFlowRerankClient(
            AiRagConfig aiRagConfig,
            @Nullable AiMetricsCollector metricsCollector,
            HttpClient httpClient) {
        this.aiRagConfig = aiRagConfig;
        this.metricsCollector = metricsCollector;
        this.httpClient = httpClient;
    }

    @Override
    public boolean isAvailable() {
        return aiRagConfig != null && aiRagConfig.isRerankAvailable();
    }

    @Override
    public List<RerankHit> rerank(String query, List<String> documents, int topN) {
        if (!isAvailable() || !StringUtils.hasText(query) || documents == null || documents.isEmpty()) {
            return List.of();
        }
        AiRagConfig.Rerank cfg = aiRagConfig.getRerank();
        int effectiveTopN = Math.max(1, Math.min(topN, documents.size()));
        String endpoint = OpenAiCompatibleEmbeddingClient.normalizeEndpoint(cfg.getBaseUrl(), "/rerank");

        JSONObject payload = new JSONObject();
        payload.put("model", cfg.getModel());
        payload.put("query", query);
        payload.put("documents", documents);
        payload.put("top_n", effectiveTopN);

        HttpRequest httpRequest = HttpRequest.newBuilder()
                .uri(URI.create(endpoint))
                .timeout(Duration.ofSeconds(Math.max(5, cfg.getTimeoutSeconds())))
                .header("Content-Type", "application/json")
                .header("Authorization", "Bearer " + cfg.getApiKey().trim())
                .POST(HttpRequest.BodyPublishers.ofString(payload.toJSONString(), StandardCharsets.UTF_8))
                .build();

        long startMs = System.currentTimeMillis();
        boolean success = false;
        try {
            HttpResponse<String> resp;
            try {
                resp = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            } catch (IOException ex) {
                log.warn("[RAG Rerank] 首次请求异常，尝试快速重试: {}", ex.getMessage());
                resp = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            }

            if (resp.statusCode() != 200) {
                log.warn("[RAG Rerank] 接口返回非 200 状态: status={}, model={}", resp.statusCode(), cfg.getModel());
                return List.of();
            }

            JSONObject json = JSON.parseObject(resp.body());
            JSONArray results = json != null ? json.getJSONArray("results") : null;
            if (results == null || results.isEmpty()) {
                log.warn("[RAG Rerank] 返回 results 为空: model={}", cfg.getModel());
                return List.of();
            }

            List<RerankHit> hits = new ArrayList<>(results.size());
            for (int i = 0; i < results.size(); i++) {
                JSONObject item = results.getJSONObject(i);
                if (item == null || !item.containsKey("index")) {
                    continue;
                }
                int idx = item.getIntValue("index");
                if (idx < 0 || idx >= documents.size()) {
                    continue;
                }
                double score = item.getDoubleValue("relevance_score");
                hits.add(new RerankHit(idx, score));
            }
            hits.sort(Comparator.comparingDouble(RerankHit::relevanceScore).reversed());
            success = true;
            return hits;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("[RAG Rerank] 调用被中断");
            return List.of();
        } catch (Exception e) {
            log.warn("[RAG Rerank] 调用或解析异常，将优雅降级至 RRF 排序: {}", e.getMessage());
            return List.of();
        } finally {
            recordStage("rerank", success, System.currentTimeMillis() - startMs);
        }
    }

    private void recordStage(String stage, boolean success, long durationMs) {
        if (metricsCollector != null) {
            metricsCollector.recordRagStage(stage, success, durationMs);
        }
    }
}
