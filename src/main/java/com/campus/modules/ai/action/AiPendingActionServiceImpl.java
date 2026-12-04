package com.campus.modules.ai.action;

import com.alibaba.fastjson2.JSON;
import com.campus.common.exception.BusinessException;
import com.campus.common.result.ResultCode;
import com.campus.modules.activity.dto.ActivitySignupDTO;
import com.campus.modules.activity.dto.ActivitySignupVO;
import com.campus.modules.activity.service.StudentActivityService;
import com.campus.modules.ai.config.AiConfig;
import com.campus.modules.ai.metrics.AiMetricsCollector;
import com.campus.modules.mall.dto.GiftExchangeDTO;
import com.campus.modules.mall.dto.GiftExchangeVO;
import com.campus.modules.mall.service.StudentGiftService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * 基于 Redis 原子 GETDEL 的 AI HITL 待确认动作服务实现
 */
@Slf4j
@Service
public class AiPendingActionServiceImpl implements AiPendingActionService {

    private static final String KEY_PREFIX = "ai:action:pending:";

    private final StringRedisTemplate redisTemplate;
    private final StudentActivityService studentActivityService;
    private final StudentGiftService studentGiftService;
    private final AiConfig aiConfig;
    private final AiMetricsCollector metricsCollector;

    @Autowired
    public AiPendingActionServiceImpl(
            StringRedisTemplate redisTemplate,
            StudentActivityService studentActivityService,
            StudentGiftService studentGiftService,
            AiConfig aiConfig,
            @Nullable AiMetricsCollector metricsCollector) {
        this.redisTemplate = redisTemplate;
        this.studentActivityService = studentActivityService;
        this.studentGiftService = studentGiftService;
        this.aiConfig = aiConfig;
        this.metricsCollector = metricsCollector;
    }

    @Override
    public PendingActionPayload createAction(
            Long studentId,
            PendingActionType actionType,
            Long targetId,
            String targetTitle,
            Integer quantity,
            Integer pointsDelta,
            String summary,
            Map<String, Object> details) {
        if (studentId == null) {
            throw new BusinessException(ResultCode.UNAUTHORIZED.getCode(), "请先登录学生账号");
        }
        if (actionType == null || targetId == null) {
            throw new BusinessException(ResultCode.BAD_REQUEST.getCode(), "待确认动作参数不完整");
        }

        int ttlSeconds = (aiConfig != null && aiConfig.getAgent() != null)
                ? Math.max(30, aiConfig.getAgent().getActionTokenTtlSeconds())
                : 180;
        String token = UUID.randomUUID().toString().replace("-", "");
        long expiresAt = System.currentTimeMillis() + ttlSeconds * 1000L;

        PendingActionPayload payload = new PendingActionPayload(
                token,
                actionType,
                studentId,
                targetId,
                targetTitle,
                quantity,
                pointsDelta,
                summary,
                details != null ? details : Map.of(),
                expiresAt
        );

        String key = buildKey(studentId, token);
        redisTemplate.opsForValue().set(key, JSON.toJSONString(payload), ttlSeconds, TimeUnit.SECONDS);
        recordMetric(actionType.name(), "created");
        return payload;
    }

    @Override
    public AiActionConfirmVO confirmOrCancel(String actionToken, Long studentId, boolean cancel) {
        if (studentId == null) {
            throw new BusinessException(ResultCode.FORBIDDEN.getCode(), "仅支持已登录学生本人确认操作");
        }
        if (!StringUtils.hasText(actionToken)) {
            throw new BusinessException(ResultCode.BAD_REQUEST.getCode(), "操作确认令牌不能为空");
        }

        String key = buildKey(studentId, actionToken.trim());
        String raw = redisTemplate.opsForValue().getAndDelete(key);
        if (!StringUtils.hasText(raw)) {
            recordMetric("UNKNOWN", "expired");
            throw new BusinessException(ResultCode.BAD_REQUEST.getCode(), "确认卡片已过期、已处理或不存在，请重新向小智发起操作");
        }

        PendingActionPayload payload = JSON.parseObject(raw, PendingActionPayload.class);
        if (payload == null || payload.actionType() == null || !studentId.equals(payload.studentId())) {
            recordMetric("UNKNOWN", "failed");
            throw new BusinessException(ResultCode.FORBIDDEN.getCode(), "操作确认令牌归属校验失败");
        }

        String actionTypeName = payload.actionType().name();
        if (cancel) {
            recordMetric(actionTypeName, "cancelled");
            return AiActionConfirmVO.builder()
                    .status("CANCELLED")
                    .actionType(actionTypeName)
                    .title(payload.targetTitle())
                    .message("已取消该操作")
                    .resultData(Map.of())
                    .build();
        }

        try {
            if (payload.actionType() == PendingActionType.ACTIVITY_SIGNUP) {
                ActivitySignupDTO dto = new ActivitySignupDTO();
                dto.setActivityId(payload.targetId());
                ActivitySignupVO vo = studentActivityService.signup(dto);

                Map<String, Object> resultData = new LinkedHashMap<>();
                resultData.put("activityId", payload.targetId());
                resultData.put("status", vo.getStatus());
                resultData.put("waitlist", vo.isWaitlist());
                if (vo.getQueueNumber() != null) {
                    resultData.put("queueNumber", vo.getQueueNumber());
                }

                recordMetric(actionTypeName, "executed");
                return AiActionConfirmVO.builder()
                        .status("EXECUTED")
                        .actionType(actionTypeName)
                        .title(payload.targetTitle())
                        .message(StringUtils.hasText(vo.getMessage()) ? vo.getMessage() : "活动报名处理完成")
                        .resultData(resultData)
                        .build();
            }

            if (payload.actionType() == PendingActionType.GIFT_EXCHANGE) {
                int qty = (payload.quantity() != null && payload.quantity() > 0) ? payload.quantity() : 1;
                GiftExchangeDTO dto = new GiftExchangeDTO();
                dto.setGiftId(payload.targetId());
                dto.setQuantity(qty);
                // 严禁使用 EXT- 前缀（否则会触发商城详情页专用防重 Token 校验）
                dto.setRequestId("AI-" + payload.actionToken());

                GiftExchangeVO vo = studentGiftService.exchangeGift(dto, studentId);
                Map<String, Object> resultData = new LinkedHashMap<>();
                resultData.put("giftId", payload.targetId());
                resultData.put("orderNo", vo.getOrderNo());
                resultData.put("pickupCode", vo.getPickupCode());
                resultData.put("pointsCost", vo.getPointsCost());
                resultData.put("remainPoints", vo.getRemainPoints());
                resultData.put("giftName", vo.getGiftName());
                resultData.put("quantity", vo.getQuantity());

                recordMetric(actionTypeName, "executed");
                return AiActionConfirmVO.builder()
                        .status("EXECUTED")
                        .actionType(actionTypeName)
                        .title(payload.targetTitle())
                        .message(String.format("兑换成功！订单号 %s，提货核销码：%s", vo.getOrderNo(), vo.getPickupCode()))
                        .resultData(resultData)
                        .build();
            }

            recordMetric(actionTypeName, "failed");
            throw new BusinessException(ResultCode.BAD_REQUEST.getCode(), "不支持的待确认操作类型");
        } catch (BusinessException e) {
            recordMetric(actionTypeName, "failed");
            throw e;
        } catch (Exception e) {
            recordMetric(actionTypeName, "failed");
            log.error("执行 AI 确认动作异常: studentId={}, actionType={}, targetId={}",
                    studentId, actionTypeName, payload.targetId(), e);
            throw new BusinessException(ResultCode.ERROR.getCode(), "执行操作失败：" + e.getMessage());
        }
    }

    static String buildKey(Long studentId, String actionToken) {
        return KEY_PREFIX + studentId + ":" + actionToken;
    }

    private void recordMetric(String actionType, String outcome) {
        if (metricsCollector != null) {
            metricsCollector.recordActionConfirm(actionType, outcome);
        }
    }
}
