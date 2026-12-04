package com.campus.modules.ai.client.impl;

import com.campus.modules.ai.client.AbstractOpenAiCompatibleLlmClient;
import com.campus.modules.ai.client.dto.LlmChatRequest;
import com.campus.modules.ai.config.AiConfig;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

/**
 * 备用 OpenAI 兼容协议大模型客户端 (主通道限流 429 / 5xx / 超时时自动 Failover)
 */
@Component("fallbackOpenAiLlmClient")
public class FallbackOpenAiLlmClient extends AbstractOpenAiCompatibleLlmClient {

    public FallbackOpenAiLlmClient(AiConfig aiConfig) {
        super(aiConfig);
    }

    @Override
    public String getProvider() {
        AiConfig.Fallback fb = aiConfig != null ? aiConfig.getFallback() : null;
        if (fb != null && StringUtils.hasText(fb.getProvider())) {
            return fb.getProvider().trim().toLowerCase();
        }
        return "fallback";
    }

    @Override
    protected String getDefaultBaseUrl() {
        return "https://api.siliconflow.cn/v1";
    }

    @Override
    protected String getDefaultModel() {
        return "Qwen/Qwen2.5-7B-Instruct";
    }

    @Override
    protected String getEffectiveBaseUrl() {
        AiConfig.Fallback fb = aiConfig != null ? aiConfig.getFallback() : null;
        if (fb != null && StringUtils.hasText(fb.getBaseUrl())) {
            return fb.getBaseUrl().trim();
        }
        return getDefaultBaseUrl();
    }

    /**
     * 始终使用备用通道自身配置的模型代号，避免透传主通道模型名导致上游 400。
     */
    @Override
    protected String getEffectiveModel(LlmChatRequest request) {
        return getConfiguredModel();
    }

    public String getConfiguredModel() {
        AiConfig.Fallback fb = aiConfig != null ? aiConfig.getFallback() : null;
        if (fb != null && StringUtils.hasText(fb.getModel())) {
            return fb.getModel().trim();
        }
        return getDefaultModel();
    }

    @Override
    protected String getEffectiveApiKey() {
        AiConfig.Fallback fb = aiConfig != null ? aiConfig.getFallback() : null;
        return fb != null && fb.getApiKey() != null ? fb.getApiKey().trim() : "";
    }

    @Override
    protected int getEffectiveTimeoutSeconds() {
        AiConfig.Fallback fb = aiConfig != null ? aiConfig.getFallback() : null;
        if (fb != null && fb.getTimeoutSeconds() > 0) {
            return fb.getTimeoutSeconds();
        }
        return super.getEffectiveTimeoutSeconds();
    }

    @Override
    public boolean isAvailable() {
        AiConfig.Fallback fb = aiConfig != null ? aiConfig.getFallback() : null;
        return aiConfig != null
                && aiConfig.isEnabled()
                && fb != null
                && fb.isEnabled()
                && StringUtils.hasText(getEffectiveApiKey());
    }
}
