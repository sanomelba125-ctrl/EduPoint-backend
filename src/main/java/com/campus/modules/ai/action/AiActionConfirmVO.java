package com.campus.modules.ai.action;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.Map;

/**
 * AI 待确认动作确认/取消响应结果
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class AiActionConfirmVO {

    private String status;
    private String actionType;
    private String title;
    private String message;
    private Map<String, Object> resultData;
}
