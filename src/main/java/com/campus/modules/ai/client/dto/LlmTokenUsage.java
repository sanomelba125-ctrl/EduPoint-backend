package com.campus.modules.ai.client.dto;

/**
 * 大模型单次调用 Token 用量统计 (Java 17 record)
 */
public record LlmTokenUsage(
        int promptTokens,
        int completionTokens,
        int totalTokens,
        boolean estimated
) {

    /**
     * 厂商返回的真实 Token 用量
     */
    public static LlmTokenUsage actual(int promptTokens, int completionTokens, int totalTokens) {
        int safePrompt = Math.max(0, promptTokens);
        int safeCompletion = Math.max(0, completionTokens);
        int safeTotal = totalTokens > 0 ? totalTokens : (safePrompt + safeCompletion);
        return new LlmTokenUsage(safePrompt, safeCompletion, safeTotal, false);
    }

    /**
     * 流式场景厂商未返回 usage 时的保守字符估算（按约 0.6 token/char 估算）
     */
    public static LlmTokenUsage estimated(int inputChars, int outputChars) {
        int estPrompt = inputChars > 0 ? Math.max(1, (int) Math.ceil(inputChars * 0.6)) : 0;
        int estCompletion = outputChars > 0 ? Math.max(1, (int) Math.ceil(outputChars * 0.6)) : 0;
        return new LlmTokenUsage(estPrompt, estCompletion, estPrompt + estCompletion, true);
    }
}
