package com.campus.modules.ai.rag;

import com.campus.modules.ai.client.LlmClient;
import com.campus.modules.ai.client.LlmClientFactory;
import com.campus.modules.ai.client.dto.LlmChatRequest;
import com.campus.modules.ai.client.dto.LlmChatResponse;
import com.campus.modules.ai.config.AiConfig;
import com.campus.modules.ai.config.AiRagConfig;
import com.campus.modules.ai.metrics.AiMetricsCollector;
import com.campus.modules.ai.service.ConversationMemoryContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 多轮指代与省略查询改写器（将 "它能退吗？" 还原为独立可检索查询）
 */
@Slf4j
@Component
public class QueryRewriter {

    private static final int SHORT_QUERY_THRESHOLD = 18;
    private static final int MAX_REWRITTEN_CHARS = 120;
    private static final Set<String> ANAPHORIC_MARKERS = Set.of(
            "它", "这个", "那个", "这", "那", "上面", "刚才", "前面",
            "还有吗", "怎么弄", "怎么领", "可以取消吗", "要多少", "多久",
            "条件呢", "怎么办", "在哪里", "什么时候", "能退吗", "算吗"
    );

    private static final String REWRITE_SYSTEM_PROMPT = """
            你是校园活动积分平台的搜索查询改写助手。
            任务：结合历史对话背景，将用户最后一句包含指代词或省略信息的追问，改写为一句语义完整、独立、适合知识库检索的简体中文查询。
            严格规则：
            1. 仅输出改写后的一行检索句，不要输出解释、引号、前缀或标点修饰。
            2. 严禁编造或引入历史记录中不存在的个人敏感信息（如学号、订单号、提货码、余额）。
            3. 若原问题已经语义完整无需改写，请原样输出。""";

    private final AiConfig aiConfig;
    private final AiRagConfig aiRagConfig;
    private final LlmClientFactory llmClientFactory;
    private final AiMetricsCollector metricsCollector;

    @Autowired
    public QueryRewriter(
            AiConfig aiConfig,
            AiRagConfig aiRagConfig,
            @Nullable LlmClientFactory llmClientFactory,
            @Nullable AiMetricsCollector metricsCollector) {
        this.aiConfig = aiConfig;
        this.aiRagConfig = aiRagConfig;
        this.llmClientFactory = llmClientFactory;
        this.metricsCollector = metricsCollector;
    }

    public static boolean needsRewrite(String question) {
        if (!StringUtils.hasText(question)) {
            return false;
        }
        String trimmed = question.trim();
        if (trimmed.length() <= SHORT_QUERY_THRESHOLD) {
            return true;
        }
        for (String marker : ANAPHORIC_MARKERS) {
            if (trimmed.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    public String rewrite(String question, @Nullable ConversationMemoryContext memory) {
        if (!StringUtils.hasText(question)) {
            return question;
        }
        String original = question.trim();
        if (aiRagConfig != null && !aiRagConfig.isRewriteEnabled()) {
            return original;
        }
        if (memory == null) {
            return original;
        }
        boolean hasRecent = memory.recentMessages() != null && !memory.recentMessages().isEmpty();
        if (!hasRecent && !memory.hasSummary()) {
            return original;
        }
        if (!needsRewrite(original) || llmClientFactory == null) {
            return original;
        }

        LlmClient client = llmClientFactory.getPrimaryClient();
        if (client == null || !client.isAvailable()) {
            return original;
        }

        long startMs = System.currentTimeMillis();
        boolean success = false;
        try {
            List<Map<String, Object>> messages = new ArrayList<>();
            StringBuilder sys = new StringBuilder(REWRITE_SYSTEM_PROMPT);
            if (memory.hasSummary()) {
                sys.append("\n\n【历史摘要】：").append(memory.summary());
            }
            messages.add(Map.of("role", "system", "content", sys.toString()));

            if (hasRecent) {
                List<Map<String, Object>> recent = memory.recentMessages();
                int fromIdx = Math.max(0, recent.size() - 4);
                for (int i = fromIdx; i < recent.size(); i++) {
                    messages.add(recent.get(i));
                }
            }
            messages.add(Map.of("role", "user", "content", "需要改写的追问：" + original));

            String model = aiConfig != null ? aiConfig.getModel() : null;
            LlmChatRequest req = new LlmChatRequest(
                    model,
                    messages,
                    null,
                    null,
                    0.0,
                    128,
                    "none",
                    false
            );
            LlmChatResponse resp = client.chat(req);
            if (resp == null || !resp.success() || !StringUtils.hasText(resp.content())) {
                return original;
            }

            String candidate = sanitizeRewritten(resp.content());
            if (!StringUtils.hasText(candidate) || candidate.length() > MAX_REWRITTEN_CHARS) {
                return original;
            }
            success = true;
            log.debug("【RAG QueryRewrite】'{}' -> '{}'", original, candidate);
            return candidate;
        } catch (Exception e) {
            log.warn("【RAG QueryRewrite】改写异常，回退原始查询: {}", e.getMessage());
            return original;
        } finally {
            if (metricsCollector != null) {
                metricsCollector.recordRagStage("rewrite", success, System.currentTimeMillis() - startMs);
            }
        }
    }

    private String sanitizeRewritten(String raw) {
        String text = raw.replace("\r", " ").replace("\n", " ").trim();
        if (text.length() >= 2) {
            char first = text.charAt(0);
            char last = text.charAt(text.length() - 1);
            if ((first == '"' && last == '"')
                    || (first == '\'' && last == '\'')
                    || (first == '「' && last == '」')
                    || (first == '“' && last == '”')) {
                text = text.substring(1, text.length() - 1).trim();
            }
        }
        return text;
    }
}
