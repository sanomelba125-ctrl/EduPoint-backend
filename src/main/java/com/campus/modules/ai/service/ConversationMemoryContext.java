package com.campus.modules.ai.service;

import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * 多轮对话记忆上下文（滚动摘要 + 热窗口近期消息）
 */
public record ConversationMemoryContext(
        String summary,
        List<Map<String, Object>> recentMessages
) {
    public static ConversationMemoryContext empty() {
        return new ConversationMemoryContext(null, Collections.emptyList());
    }

    public boolean hasSummary() {
        return summary != null && !summary.isBlank();
    }

    public boolean isEmpty() {
        return !hasSummary() && (recentMessages == null || recentMessages.isEmpty());
    }
}
