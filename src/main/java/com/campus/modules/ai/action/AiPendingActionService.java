package com.campus.modules.ai.action;

import java.util.Map;

/**
 * AI Agent 写操作人类在环（HITL）待确认动作管理服务
 */
public interface AiPendingActionService {

    PendingActionPayload createAction(
            Long studentId,
            PendingActionType actionType,
            Long targetId,
            String targetTitle,
            Integer quantity,
            Integer pointsDelta,
            String summary,
            Map<String, Object> details
    );

    AiActionConfirmVO confirmOrCancel(String actionToken, Long studentId, boolean cancel);
}
