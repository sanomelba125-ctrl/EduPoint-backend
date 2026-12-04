package com.campus.modules.ai.action;

import java.util.Map;

/**
 * Redis 中暂存的 AI 待确认业务动作载荷（TTL 限时且仅限本人一次性消费）
 */
public record PendingActionPayload(
        String actionToken,
        PendingActionType actionType,
        Long studentId,
        Long targetId,
        String targetTitle,
        Integer quantity,
        Integer pointsDelta,
        String summary,
        Map<String, Object> details,
        long expiresAtEpochMs
) {
}
