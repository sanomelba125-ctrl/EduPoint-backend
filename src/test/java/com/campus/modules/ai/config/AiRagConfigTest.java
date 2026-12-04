package com.campus.modules.ai.config;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("Day 2: AiRagConfig 硅基流动免费模型配置与开关校验单测")
class AiRagConfigTest {

    @Test
    @DisplayName("默认模型必须使用无 Pro/ 前缀的免费版 BAAI/bge-m3 与 BAAI/bge-reranker-v2-m3")
    void shouldUseFreeSiliconFlowModelDefaults() {
        AiRagConfig config = new AiRagConfig();

        assertTrue(config.isEnabled());
        assertEquals("https://api.siliconflow.cn/v1", config.getEmbedding().getBaseUrl());
        assertEquals("BAAI/bge-m3", config.getEmbedding().getModel());
        assertFalse(config.getEmbedding().getModel().startsWith("Pro/"));

        assertEquals("https://api.siliconflow.cn/v1", config.getRerank().getBaseUrl());
        assertEquals("BAAI/bge-reranker-v2-m3", config.getRerank().getModel());
        assertFalse(config.getRerank().getModel().startsWith("Pro/"));
        assertEquals(3, config.getRerank().getTopN());
        assertEquals(0.35, config.getRerank().getMinScore(), 1e-6);
    }

    @Test
    @DisplayName("isEmbeddingAvailable 与 isRerankAvailable 校验密钥与三级开关")
    void shouldValidateAvailabilityFlags() {
        AiRagConfig config = new AiRagConfig();
        assertFalse(config.isEmbeddingAvailable());
        assertFalse(config.isRerankAvailable());

        config.getEmbedding().setApiKey("test-key");
        config.getRerank().setApiKey("test-key");
        assertTrue(config.isEmbeddingAvailable());
        assertTrue(config.isRerankAvailable());

        config.getRerank().setEnabled(false);
        assertTrue(config.isEmbeddingAvailable());
        assertFalse(config.isRerankAvailable());

        config.setEnabled(false);
        assertFalse(config.isEmbeddingAvailable());
        assertFalse(config.isRerankAvailable());
    }
}
