package com.campus.modules.ai.rag.client;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.campus.modules.ai.config.AiRagConfig;
import com.campus.modules.ai.metrics.AiMetricsCollector;
import com.campus.modules.ai.rag.VectorMath;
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
import java.util.Collections;
import java.util.List;

/**
 * OpenAI 兼容协议向量嵌入客户端（SiliconFlow BAAI/bge-m3 等）
 */
@Slf4j
@Component
public class OpenAiCompatibleEmbeddingClient implements EmbeddingClient {

    private static final int MAX_BATCH_SIZE = 16;

    private final AiRagConfig aiRagConfig;
    private final AiMetricsCollector metricsCollector;
    private final HttpClient httpClient;

    @Autowired
    public OpenAiCompatibleEmbeddingClient(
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

    public OpenAiCompatibleEmbeddingClient(
            AiRagConfig aiRagConfig,
            @Nullable AiMetricsCollector metricsCollector,
            HttpClient httpClient) {
        this.aiRagConfig = aiRagConfig;
        this.metricsCollector = metricsCollector;
        this.httpClient = httpClient;
    }

    @Override
    public boolean isAvailable() {
        return aiRagConfig != null && aiRagConfig.isEmbeddingAvailable();
    }

    @Override
    public String getModelName() {
        return aiRagConfig != null && aiRagConfig.getEmbedding() != null
                ? aiRagConfig.getEmbedding().getModel()
                : "";
    }

    @Override
    public float[] embed(String text) {
        if (!StringUtils.hasText(text) || !isAvailable()) {
            return null;
        }
        List<float[]> vectors = embedBatch(List.of(text));
        return vectors.isEmpty() ? null : vectors.get(0);
    }

    @Override
    public List<float[]> embedBatch(List<String> texts) {
        if (texts == null || texts.isEmpty() || !isAvailable()) {
            return List.of();
        }
        List<float[]> results = new ArrayList<>(Collections.nCopies(texts.size(), null));
        for (int start = 0; start < texts.size(); start += MAX_BATCH_SIZE) {
            int end = Math.min(start + MAX_BATCH_SIZE, texts.size());
            List<String> slice = texts.subList(start, end);
            List<float[]> sliceVecs = invokeEmbeddingSlice(slice);
            for (int i = 0; i < sliceVecs.size() && (start + i) < results.size(); i++) {
                results.set(start + i, sliceVecs.get(i));
            }
        }
        return results;
    }

    private List<float[]> invokeEmbeddingSlice(List<String> slice) {
        AiRagConfig.Embedding cfg = aiRagConfig.getEmbedding();
        String endpoint = normalizeEndpoint(cfg.getBaseUrl(), "/embeddings");
        JSONObject payload = new JSONObject();
        payload.put("model", cfg.getModel());
        payload.put("input", slice);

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
                log.warn("[RAG Embedding] 首次请求异常，尝试快速重试: {}", ex.getMessage());
                resp = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            }

            if (resp.statusCode() != 200) {
                log.warn("[RAG Embedding] 接口返回非 200 状态: status={}, model={}", resp.statusCode(), cfg.getModel());
                return Collections.nCopies(slice.size(), null);
            }

            JSONObject json = JSON.parseObject(resp.body());
            JSONArray data = json != null ? json.getJSONArray("data") : null;
            if (data == null || data.isEmpty()) {
                log.warn("[RAG Embedding] 返回 data 为空: model={}", cfg.getModel());
                return Collections.nCopies(slice.size(), null);
            }

            List<float[]> ordered = new ArrayList<>(Collections.nCopies(slice.size(), null));
            for (int i = 0; i < data.size(); i++) {
                JSONObject item = data.getJSONObject(i);
                if (item == null) {
                    continue;
                }
                int idx = item.containsKey("index") ? item.getIntValue("index") : i;
                if (idx < 0 || idx >= slice.size()) {
                    continue;
                }
                JSONArray embArr = item.getJSONArray("embedding");
                if (embArr == null || embArr.isEmpty()) {
                    continue;
                }
                float[] raw = new float[embArr.size()];
                for (int d = 0; d < embArr.size(); d++) {
                    raw[d] = embArr.getFloatValue(d);
                }
                ordered.set(idx, VectorMath.normalize(raw));
            }
            success = true;
            return ordered;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.warn("[RAG Embedding] 调用被中断");
            return Collections.nCopies(slice.size(), null);
        } catch (Exception e) {
            log.warn("[RAG Embedding] 调用或解析异常: {}", e.getMessage());
            return Collections.nCopies(slice.size(), null);
        } finally {
            recordStage("embed", success, System.currentTimeMillis() - startMs);
        }
    }

    static String normalizeEndpoint(String baseUrl, String suffix) {
        String base = baseUrl != null ? baseUrl.trim() : "";
        while (base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base.endsWith(suffix) ? base : base + suffix;
    }

    private void recordStage(String stage, boolean success, long durationMs) {
        if (metricsCollector != null) {
            metricsCollector.recordRagStage(stage, success, durationMs);
        }
    }
}
