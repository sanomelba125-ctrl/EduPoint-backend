package com.campus.modules.ai.service.impl;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.campus.common.util.TraceUtil;
import com.campus.modules.ai.client.LlmClient;
import com.campus.modules.ai.client.LlmClientFactory;
import com.campus.modules.ai.client.dto.LlmChatRequest;
import com.campus.modules.ai.client.dto.LlmChatResponse;
import com.campus.modules.ai.config.AiConfig;
import com.campus.modules.ai.metrics.AiMetricsCollector;
import com.campus.modules.ai.service.AiConversationMemoryService;
import com.campus.modules.ai.service.AiMessageService;
import com.campus.modules.ai.service.ConversationMemoryContext;
import com.campus.modules.ai.util.DataDesensitizer;
import com.campus.modules.ai.vo.AiChatMessageVO;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * AI 多轮对话记忆服务实现（Redis 滑动窗口 + 异步滚动摘要压缩 + 公私域隐私隔离）
 */
@Slf4j
@Service
public class AiConversationMemoryServiceImpl implements AiConversationMemoryService, DisposableBean {

    public static final String LOCAL_AGENT_REDACTED_PLACEHOLDER = "[已通过本地安全工具完成个人账户查询，明细仅本地可见]";

    private static final String MSG_KEY_PREFIX = "ai:memory:msg:";
    private static final String SUM_KEY_PREFIX = "ai:memory:sum:";
    private static final String LOCK_KEY_PREFIX = "ai:memory:sum:lock:";
    private static final Set<String> EXCLUDED_SOURCES = Set.of("SECURITY_GUARD", "ERROR", "BUSY", "SYSTEM");

    private final StringRedisTemplate redisTemplate;
    private final AiMessageService aiMessageService;
    private final LlmClientFactory llmClientFactory;
    private final AiConfig aiConfig;
    private final AiMetricsCollector metricsCollector;

    /** 异步滚动摘要压缩有界线程池 */
    private final ThreadPoolExecutor summaryExecutor = new ThreadPoolExecutor(
            1,
            2,
            60L,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(64),
            new ThreadFactory() {
                private final AtomicInteger seq = new AtomicInteger(1);

                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "ai-memory-summary-" + seq.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                }
            },
            new ThreadPoolExecutor.DiscardOldestPolicy()
    );

    @Autowired
    public AiConversationMemoryServiceImpl(
            @Nullable StringRedisTemplate redisTemplate,
            AiMessageService aiMessageService,
            @Nullable LlmClientFactory llmClientFactory,
            AiConfig aiConfig,
            @Nullable AiMetricsCollector metricsCollector) {
        this.redisTemplate = redisTemplate;
        this.aiMessageService = aiMessageService;
        this.llmClientFactory = llmClientFactory;
        this.aiConfig = aiConfig != null ? aiConfig : new AiConfig();
        this.metricsCollector = metricsCollector;
    }

    @Override
    @PreDestroy
    public void destroy() {
        summaryExecutor.shutdown();
        try {
            if (!summaryExecutor.awaitTermination(3, TimeUnit.SECONDS)) {
                summaryExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            summaryExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public ConversationMemoryContext loadContext(Long studentId, String conversationId, String currentUserQuestion) {
        AiConfig.Memory memCfg = memoryConfig();
        if (!memCfg.isEnabled() || redisTemplate == null || isSharedAnonymousSession(studentId, conversationId)) {
            return ConversationMemoryContext.empty();
        }

        String convKey = normalizeConversationId(conversationId);
        String msgKey = buildMessageKey(studentId, convKey);
        String sumKey = buildSummaryKey(studentId, convKey);

        try {
            String summary = redisTemplate.opsForValue().get(sumKey);
            List<String> rawList = redisTemplate.opsForList().range(msgKey, 0, -1);

            if (rawList != null && !rawList.isEmpty()) {
                List<Map<String, Object>> recent = parseMessages(rawList, memCfg.getWindowRounds() * 2);
                refreshTtl(msgKey, sumKey, memCfg.getTtlMinutes());
                recordOp("hit");
                return new ConversationMemoryContext(summary, recent);
            }

            // Redis 冷启动未命中，回源数据库加载历史上下文
            if (aiMessageService == null) {
                return new ConversationMemoryContext(summary, Collections.emptyList());
            }

            int windowSize = Math.max(2, memCfg.getWindowRounds() * 2);
            List<AiChatMessageVO> history = aiMessageService.getChatHistory(studentId, convKey, windowSize + 2);
            if (history == null || history.isEmpty()) {
                return new ConversationMemoryContext(summary, Collections.emptyList());
            }

            List<Map<String, Object>> sanitized = sanitizeDbHistory(history, currentUserQuestion, memCfg.getMaxMessageChars());
            if (sanitized.isEmpty()) {
                return new ConversationMemoryContext(summary, Collections.emptyList());
            }

            int fromIdx = Math.max(0, sanitized.size() - windowSize);
            List<Map<String, Object>> windowMessages = new ArrayList<>(sanitized.subList(fromIdx, sanitized.size()));

            List<String> serialized = new ArrayList<>(windowMessages.size());
            for (Map<String, Object> m : windowMessages) {
                serialized.add(JSON.toJSONString(m));
            }
            redisTemplate.opsForList().rightPushAll(msgKey, serialized);
            refreshTtl(msgKey, sumKey, memCfg.getTtlMinutes());
            recordOp("miss_backfill");

            return new ConversationMemoryContext(summary, windowMessages);
        } catch (Exception e) {
            log.warn("加载多轮对话记忆异常，自动降级为空上下文: studentId={}, conv={}, error={}",
                    studentId, convKey, e.getMessage());
            recordOp("redis_error");
            return ConversationMemoryContext.empty();
        }
    }

    @Override
    public void appendTurn(Long studentId, String conversationId, String userContent, String assistantContent) {
        AiConfig.Memory memCfg = memoryConfig();
        if (!memCfg.isEnabled() || redisTemplate == null || isSharedAnonymousSession(studentId, conversationId)) {
            return;
        }
        if (!StringUtils.hasText(userContent) || !StringUtils.hasText(assistantContent)) {
            return;
        }

        String convKey = normalizeConversationId(conversationId);
        String msgKey = buildMessageKey(studentId, convKey);
        String sumKey = buildSummaryKey(studentId, convKey);
        String lockKey = buildLockKey(studentId, convKey);

        try {
            String safeUser = sanitizeAndTruncate(userContent, memCfg.getMaxMessageChars());
            String safeAssistant = sanitizeAndTruncate(assistantContent, memCfg.getMaxMessageChars());

            String userJson = JSON.toJSONString(messageMap("user", safeUser));
            String assistantJson = JSON.toJSONString(messageMap("assistant", safeAssistant));

            Long newSize = redisTemplate.opsForList().rightPushAll(msgKey, userJson, assistantJson);
            refreshTtl(msgKey, sumKey, memCfg.getTtlMinutes());
            recordOp("append");

            int windowSize = Math.max(2, memCfg.getWindowRounds() * 2);
            int trigger = Math.max(windowSize + 2, memCfg.getSummaryTriggerMessages());
            if (newSize != null && newSize >= trigger && newSize > windowSize) {
                int overflowCount = (int) (newSize - windowSize);
                List<String> overflowRaw = redisTemplate.opsForList().range(msgKey, 0, overflowCount - 1L);
                redisTemplate.opsForList().trim(msgKey, overflowCount, -1);

                if (overflowRaw != null && !overflowRaw.isEmpty() && !summaryExecutor.isShutdown()) {
                    List<Map<String, Object>> overflowMsgs = parseMessages(overflowRaw, overflowRaw.size());
                    summaryExecutor.submit(TraceUtil.wrap(() ->
                            compressOverflowAsync(sumKey, lockKey, overflowMsgs, memCfg)));
                }
            }
        } catch (Exception e) {
            log.warn("追加多轮对话记忆异常: studentId={}, conv={}, error={}", studentId, convKey, e.getMessage());
            recordOp("redis_error");
        }
    }

    @Override
    public void clearMemory(Long studentId, String conversationId) {
        if (redisTemplate == null) {
            return;
        }
        try {
            if (StringUtils.hasText(conversationId)) {
                String convKey = normalizeConversationId(conversationId);
                redisTemplate.delete(List.of(
                        buildMessageKey(studentId, convKey),
                        buildSummaryKey(studentId, convKey),
                        buildLockKey(studentId, convKey)
                ));
                recordOp("clear");
                return;
            }
            if (studentId != null) {
                Set<String> keys = redisTemplate.keys("ai:memory:*:stu:" + studentId + ":*");
                if (keys != null && !keys.isEmpty()) {
                    redisTemplate.delete(keys);
                } else {
                    String convKey = normalizeConversationId(null);
                    redisTemplate.delete(List.of(
                            buildMessageKey(studentId, convKey),
                            buildSummaryKey(studentId, convKey),
                            buildLockKey(studentId, convKey)
                    ));
                }
                recordOp("clear");
            }
        } catch (Exception e) {
            log.warn("清理多轮对话记忆异常: studentId={}, conv={}, error={}", studentId, conversationId, e.getMessage());
            recordOp("redis_error");
        }
    }

    private void compressOverflowAsync(String sumKey, String lockKey, List<Map<String, Object>> overflowMsgs, AiConfig.Memory memCfg) {
        Boolean locked = null;
        try {
            locked = redisTemplate.opsForValue().setIfAbsent(lockKey, "1", Duration.ofSeconds(60));
            if (!Boolean.TRUE.equals(locked)) {
                return;
            }
            String existingSummary = redisTemplate.opsForValue().get(sumKey);
            String compressed = buildSummary(existingSummary, overflowMsgs, memCfg.getMaxSummaryChars());
            if (StringUtils.hasText(compressed)) {
                redisTemplate.opsForValue().set(sumKey, compressed, Duration.ofMinutes(memCfg.getTtlMinutes()));
                recordOp("summary_compressed");
            }
        } catch (Exception e) {
            log.warn("异步压缩多轮摘要异常: {}", e.getMessage());
            recordOp("redis_error");
        } finally {
            if (Boolean.TRUE.equals(locked)) {
                try {
                    redisTemplate.delete(lockKey);
                } catch (Exception ignored) {
                }
            }
        }
    }

    private String buildSummary(String existingSummary, List<Map<String, Object>> overflowMsgs, int maxSummaryChars) {
        String llmSummary = tryLlmSummary(existingSummary, overflowMsgs, maxSummaryChars);
        if (StringUtils.hasText(llmSummary)) {
            return truncate(llmSummary.trim(), maxSummaryChars);
        }
        return buildDeterministicSummary(existingSummary, overflowMsgs, maxSummaryChars);
    }

    private String tryLlmSummary(String existingSummary, List<Map<String, Object>> overflowMsgs, int maxSummaryChars) {
        if (llmClientFactory == null || !aiConfig.isEnabled()) {
            return null;
        }
        try {
            LlmClient client = llmClientFactory.getPrimaryClient();
            if (client == null || !client.isAvailable() || "local".equalsIgnoreCase(client.getProvider())) {
                return null;
            }
            StringBuilder transcript = new StringBuilder();
            if (StringUtils.hasText(existingSummary)) {
                transcript.append("已有摘要：").append(existingSummary).append("\n");
            }
            transcript.append("新增对话片段：\n");
            for (Map<String, Object> m : overflowMsgs) {
                transcript.append(m.get("role")).append(": ").append(m.get("content")).append("\n");
            }

            List<Map<String, Object>> reqMsgs = List.of(
                    Map.of("role", "system", "content",
                            "请把以下多轮校园客服对话压缩为不超过" + maxSummaryChars + "字的中文摘要，保留学生核心意图与关键上下文，禁止编造任何数据，不要输出多余格式。"),
                    Map.of("role", "user", "content", transcript.toString())
            );
            LlmChatRequest req = new LlmChatRequest(
                    aiConfig.getModel(),
                    reqMsgs,
                    null,
                    null,
                    0.1,
                    300,
                    "none",
                    false
            );
            LlmChatResponse resp = client.chat(req);
            if (resp != null && resp.success() && StringUtils.hasText(resp.content())) {
                return DataDesensitizer.desensitize(resp.content());
            }
        } catch (Exception e) {
            log.debug("LLM 生成多轮摘要失败，自动降级本地提取式压缩: {}", e.getMessage());
        }
        return null;
    }

    private String buildDeterministicSummary(String existingSummary, List<Map<String, Object>> overflowMsgs, int maxSummaryChars) {
        StringBuilder sb = new StringBuilder();
        if (StringUtils.hasText(existingSummary)) {
            sb.append(existingSummary.trim());
        }
        for (Map<String, Object> m : overflowMsgs) {
            String role = "user".equals(m.get("role")) ? "问" : "答";
            String content = m.get("content") != null ? m.get("content").toString().replaceAll("\\s+", " ").trim() : "";
            if (!StringUtils.hasText(content)) {
                continue;
            }
            if (sb.length() > 0) {
                sb.append("；");
            }
            sb.append(role).append(":").append(truncate(content, 60));
        }
        String merged = sb.toString();
        if (merged.length() > maxSummaryChars) {
            return merged.substring(merged.length() - maxSummaryChars);
        }
        return merged;
    }

    private List<Map<String, Object>> sanitizeDbHistory(
            List<AiChatMessageVO> history, String currentUserQuestion, int maxMessageChars) {
        List<AiChatMessageVO> filtered = new ArrayList<>();
        for (AiChatMessageVO vo : history) {
            if (vo == null || !StringUtils.hasText(vo.getRole()) || !StringUtils.hasText(vo.getContent())) {
                continue;
            }
            String role = vo.getRole().trim();
            if (!"user".equals(role) && !"assistant".equals(role)) {
                continue;
            }
            if (vo.getSource() != null && EXCLUDED_SOURCES.contains(vo.getSource().toUpperCase())) {
                continue;
            }
            filtered.add(vo);
        }

        // 入口已落库本轮 user 提问：去重最后一条与当前问题一致的 user 消息，避免模型收到双份重复输入
        if (!filtered.isEmpty() && StringUtils.hasText(currentUserQuestion)) {
            AiChatMessageVO last = filtered.get(filtered.size() - 1);
            if ("user".equals(last.getRole())
                    && currentUserQuestion.trim().equals(last.getContent().trim())) {
                filtered.remove(filtered.size() - 1);
            }
        }

        List<Map<String, Object>> result = new ArrayList<>(filtered.size());
        for (AiChatMessageVO vo : filtered) {
            String content = vo.getContent();
            if ("assistant".equals(vo.getRole()) && "LOCAL_AGENT".equalsIgnoreCase(vo.getSource())) {
                content = LOCAL_AGENT_REDACTED_PLACEHOLDER;
            } else {
                content = sanitizeAndTruncate(content, maxMessageChars);
            }
            result.add(messageMap(vo.getRole(), content));
        }
        return result;
    }

    private List<Map<String, Object>> parseMessages(List<String> rawList, int limit) {
        List<Map<String, Object>> parsed = new ArrayList<>();
        int start = Math.max(0, rawList.size() - limit);
        for (int i = start; i < rawList.size(); i++) {
            String raw = rawList.get(i);
            if (!StringUtils.hasText(raw)) {
                continue;
            }
            try {
                JSONObject obj = JSON.parseObject(raw);
                if (obj != null && StringUtils.hasText(obj.getString("role")) && StringUtils.hasText(obj.getString("content"))) {
                    parsed.add(messageMap(obj.getString("role"), obj.getString("content")));
                }
            } catch (Exception ignored) {
            }
        }
        return parsed;
    }

    private Map<String, Object> messageMap(String role, String content) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("role", role);
        map.put("content", content);
        return map;
    }

    private void refreshTtl(String msgKey, String sumKey, int ttlMinutes) {
        Duration ttl = Duration.ofMinutes(Math.max(1, ttlMinutes));
        redisTemplate.expire(msgKey, ttl);
        if (Boolean.TRUE.equals(redisTemplate.hasKey(sumKey))) {
            redisTemplate.expire(sumKey, ttl);
        }
    }

    private boolean isSharedAnonymousSession(Long studentId, String conversationId) {
        return studentId == null && (!StringUtils.hasText(conversationId) || "default".equalsIgnoreCase(conversationId.trim()));
    }

    private String normalizeConversationId(String conversationId) {
        return StringUtils.hasText(conversationId) ? conversationId.trim() : "default";
    }

    private String ownerKey(Long studentId) {
        return studentId != null ? "stu:" + studentId : "anon";
    }

    private String buildMessageKey(Long studentId, String convKey) {
        return MSG_KEY_PREFIX + ownerKey(studentId) + ":" + convKey;
    }

    private String buildSummaryKey(Long studentId, String convKey) {
        return SUM_KEY_PREFIX + ownerKey(studentId) + ":" + convKey;
    }

    private String buildLockKey(Long studentId, String convKey) {
        return LOCK_KEY_PREFIX + ownerKey(studentId) + ":" + convKey;
    }

    private String sanitizeAndTruncate(String text, int maxChars) {
        String masked = DataDesensitizer.desensitize(text.trim());
        return truncate(masked, maxChars);
    }

    private String truncate(String text, int maxChars) {
        if (text == null || maxChars <= 0 || text.length() <= maxChars) {
            return text;
        }
        return text.substring(0, maxChars) + "...";
    }

    private AiConfig.Memory memoryConfig() {
        return aiConfig.getMemory() != null ? aiConfig.getMemory() : new AiConfig.Memory();
    }

    private void recordOp(String op) {
        if (metricsCollector != null) {
            metricsCollector.recordMemoryOp(op);
        }
    }
}
