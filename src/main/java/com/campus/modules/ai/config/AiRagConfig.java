package com.campus.modules.ai.config;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;

/**
 * AI Hybrid RAG 检索增强配置（硅基流动 SiliconFlow OpenAI 兼容协议）
 * 支持 BAAI/bge-m3（Embedding）与 BAAI/bge-reranker-v2-m3（Rerank）
 */
@Data
@Configuration
@ConfigurationProperties(prefix = "ai.rag")
public class AiRagConfig {

    /** 是否启用 Hybrid RAG 检索增强 */
    private boolean enabled = true;

    /** 文档切片目标长度(字符数) */
    private int chunkSize = 400;

    /** 相邻切片重叠长度(字符数) */
    private int chunkOverlap = 60;

    /** 稠密向量召回 Top-K */
    private int vectorTopK = 10;

    /** 稀疏全文召回 Top-K */
    private int sparseTopK = 10;

    /** RRF 倒数排名融合平滑常数 */
    private int rrfK = 60;

    /** RRF 融合保留候选数 */
    private int rrfTopK = 6;

    /** 是否启用多轮指代查询改写 */
    private boolean rewriteEnabled = true;

    /** 本地 Caffeine 向量缓存过期时间(分钟) */
    private int vectorCacheTtlMinutes = 10;

    /** 启动后是否自动检查并预热知识库分块索引 */
    private boolean autoWarmupOnStartup = true;

    /** 向量嵌入服务配置 */
    private Embedding embedding = new Embedding();

    /** 精排重排序服务配置 */
    private Rerank rerank = new Rerank();

    public boolean isEmbeddingAvailable() {
        return enabled
                && embedding != null
                && embedding.isEnabled()
                && StringUtils.hasText(embedding.getApiKey())
                && StringUtils.hasText(embedding.getBaseUrl())
                && StringUtils.hasText(embedding.getModel());
    }

    public boolean isRerankAvailable() {
        return enabled
                && rerank != null
                && rerank.isEnabled()
                && StringUtils.hasText(rerank.getApiKey())
                && StringUtils.hasText(rerank.getBaseUrl())
                && StringUtils.hasText(rerank.getModel());
    }

    @Data
    public static class Embedding {
        private boolean enabled = true;
        private String baseUrl = "https://api.siliconflow.cn/v1";
        private String apiKey = "";
        private String model = "BAAI/bge-m3";
        private int timeoutSeconds = 30;
    }

    @Data
    public static class Rerank {
        private boolean enabled = true;
        private String baseUrl = "https://api.siliconflow.cn/v1";
        private String apiKey = "";
        private String model = "BAAI/bge-reranker-v2-m3";
        private int timeoutSeconds = 30;
        private int topN = 3;
        private double minScore = 0.35;
    }
}
