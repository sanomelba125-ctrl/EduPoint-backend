package com.campus.modules.ai.action;

import jakarta.validation.constraints.NotBlank;
import lombok.Data;

/**
 * 学生端 HITL 确认/取消 AI 待执行动作请求入参
 */
@Data
public class AiActionConfirmRequest {

    @NotBlank(message = "操作确认令牌不能为空")
    private String actionToken;

    private Boolean cancel = false;
}
