package com.campus.modules.ai.action;

import com.alibaba.fastjson2.JSON;
import com.campus.common.exception.BusinessException;
import com.campus.modules.activity.dto.ActivitySignupDTO;
import com.campus.modules.activity.dto.ActivitySignupVO;
import com.campus.modules.activity.service.StudentActivityService;
import com.campus.modules.ai.config.AiConfig;
import com.campus.modules.ai.metrics.AiMetricsCollector;
import com.campus.modules.mall.dto.GiftExchangeDTO;
import com.campus.modules.mall.dto.GiftExchangeVO;
import com.campus.modules.mall.service.StudentGiftService;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DisplayName("Day 3: AiPendingActionService HITL 一次性原子令牌确认与取消测试")
class AiPendingActionServiceTest {

    private StringRedisTemplate redisTemplate;
    private ValueOperations<String, String> valueOps;
    private StudentActivityService studentActivityService;
    private StudentGiftService studentGiftService;
    private SimpleMeterRegistry meterRegistry;
    private AiPendingActionServiceImpl actionService;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        redisTemplate = mock(StringRedisTemplate.class);
        valueOps = mock(ValueOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);

        studentActivityService = mock(StudentActivityService.class);
        studentGiftService = mock(StudentGiftService.class);

        AiConfig aiConfig = new AiConfig();
        aiConfig.getAgent().setActionTokenTtlSeconds(180);
        meterRegistry = new SimpleMeterRegistry();

        actionService = new AiPendingActionServiceImpl(
                redisTemplate,
                studentActivityService,
                studentGiftService,
                aiConfig,
                new AiMetricsCollector(meterRegistry)
        );
    }

    @Test
    @DisplayName("活动报名确认：createAction 写入带 TTL 的 Redis 键，GETDEL 保证仅执行一次")
    void testActivitySignupConfirmSingleUse() {
        PendingActionPayload created = actionService.createAction(
                101L,
                PendingActionType.ACTIVITY_SIGNUP,
                10L,
                "校园双创分享会",
                1,
                30,
                "正式报名「校园双创分享会」",
                Map.of("activityId", 10L)
        );

        String expectedKey = AiPendingActionServiceImpl.buildKey(101L, created.actionToken());
        verify(valueOps).set(eq(expectedKey), anyString(), eq(180L), eq(TimeUnit.SECONDS));

        when(valueOps.getAndDelete(expectedKey))
                .thenReturn(JSON.toJSONString(created))
                .thenReturn(null);
        when(studentActivityService.signup(any(ActivitySignupDTO.class)))
                .thenReturn(ActivitySignupVO.builder()
                        .status("ENROLLED")
                        .waitlist(false)
                        .message("报名成功！")
                        .build());

        AiActionConfirmVO first = actionService.confirmOrCancel(created.actionToken(), 101L, false);
        assertEquals("EXECUTED", first.getStatus());
        assertEquals("ACTIVITY_SIGNUP", first.getActionType());
        assertEquals("报名成功！", first.getMessage());

        // 第二次重放同一 actionToken 必须被原子消费拒绝
        assertThrows(BusinessException.class,
                () -> actionService.confirmOrCancel(created.actionToken(), 101L, false));
        verify(studentActivityService, times(1)).signup(any(ActivitySignupDTO.class));
    }

    @Test
    @DisplayName("礼品兑换确认：requestId 必须使用 AI- 前缀且严禁使用 EXT- 前缀")
    void testGiftExchangeConfirmUsesAiRequestIdPrefix() {
        PendingActionPayload created = new PendingActionPayload(
                "tok999",
                PendingActionType.GIFT_EXCHANGE,
                101L,
                20L,
                "校园定制保温杯",
                2,
                -160,
                "兑换「校园定制保温杯」x2 件",
                Map.of(),
                System.currentTimeMillis() + 180_000L
        );

        String key = AiPendingActionServiceImpl.buildKey(101L, "tok999");
        when(valueOps.getAndDelete(key)).thenReturn(JSON.toJSONString(created));
        when(studentGiftService.exchangeGift(any(GiftExchangeDTO.class), eq(101L)))
                .thenReturn(GiftExchangeVO.builder()
                        .orderNo("ORD20261204001")
                        .pickupCode("PICKUP12")
                        .pointsCost(160)
                        .remainPoints(240)
                        .giftName("校园定制保温杯")
                        .quantity(2)
                        .build());

        AiActionConfirmVO vo = actionService.confirmOrCancel("tok999", 101L, false);
        assertEquals("EXECUTED", vo.getStatus());
        assertEquals("PICKUP12", vo.getResultData().get("pickupCode"));

        ArgumentCaptor<GiftExchangeDTO> dtoCaptor = ArgumentCaptor.forClass(GiftExchangeDTO.class);
        verify(studentGiftService).exchangeGift(dtoCaptor.capture(), eq(101L));
        String reqId = dtoCaptor.getValue().getRequestId();
        assertTrue(reqId.startsWith("AI-"), "AI 确认兑换应使用 AI- 幂等前缀");
        assertFalse(reqId.startsWith("EXT-"), "严禁使用 EXT- 前缀以免触发详情页防重令牌校验");
    }

    @Test
    @DisplayName("用户点击取消：原子消费令牌且不调用任何领域写服务")
    void testCancelActionDoesNotMutateDomain() {
        PendingActionPayload created = new PendingActionPayload(
                "tok_cancel",
                PendingActionType.GIFT_EXCHANGE,
                101L,
                20L,
                "帆布袋",
                1,
                -50,
                "兑换帆布袋",
                Map.of(),
                System.currentTimeMillis() + 180_000L
        );
        when(valueOps.getAndDelete(AiPendingActionServiceImpl.buildKey(101L, "tok_cancel")))
                .thenReturn(JSON.toJSONString(created));

        AiActionConfirmVO vo = actionService.confirmOrCancel("tok_cancel", 101L, true);
        assertEquals("CANCELLED", vo.getStatus());
        verifyNoInteractions(studentActivityService, studentGiftService);
    }
}
