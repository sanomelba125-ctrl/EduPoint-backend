package com.campus.modules.ai.agent;

import com.alibaba.fastjson2.JSONArray;
import com.campus.modules.ai.agent.model.ToolExecutionRecord;
import com.campus.modules.ai.agent.tool.ToolRegistry;
import com.campus.modules.ai.client.LlmClient;
import com.campus.modules.ai.client.LlmClientFactory;
import com.campus.modules.ai.client.dto.LlmChatRequest;
import com.campus.modules.ai.client.dto.LlmChatResponse;
import com.campus.modules.ai.client.dto.LlmStreamConsumer;
import com.campus.modules.ai.config.AiConfig;
import com.campus.modules.ai.metrics.AiMetricsCollector;
import com.campus.modules.ai.service.AiMessageService;
import com.campus.modules.ai.service.impl.LlmAgentServiceImpl;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DisplayName("Day 3: 有界多步 ReAct 循环、防死循环与 HITL 卡片下发测试")
class AgentReActLoopTest {

    private LlmClientFactory llmClientFactory;
    private LlmClient llmClient;
    private ToolRegistry toolRegistry;
    private AiConfig aiConfig;
    private AiMessageService aiMessageService;
    private SimpleMeterRegistry meterRegistry;
    private LlmAgentServiceImpl agentService;

    @BeforeEach
    void setUp() {
        llmClientFactory = mock(LlmClientFactory.class);
        llmClient = mock(LlmClient.class);
        when(llmClientFactory.getPrimaryClient()).thenReturn(llmClient);
        when(llmClient.getProvider()).thenReturn("sensenova");
        when(llmClient.isAvailable()).thenReturn(true);

        toolRegistry = mock(ToolRegistry.class);
        when(toolRegistry.getPublicToolDefinitions()).thenReturn(new JSONArray());
        when(toolRegistry.isPublicTool(anyString())).thenReturn(true);

        aiConfig = new AiConfig();
        aiConfig.setModel("SenseNova-6.8-Flash-Lite");
        aiConfig.getAgent().setMaxSteps(5);
        aiConfig.getAgent().setMaxTotalToolCalls(6);

        aiMessageService = mock(AiMessageService.class);
        meterRegistry = new SimpleMeterRegistry();

        agentService = new LlmAgentServiceImpl(
                llmClientFactory,
                toolRegistry,
                aiConfig,
                aiMessageService,
                null,
                new AiMetricsCollector(meterRegistry),
                null
        );
    }

    @Test
    @DisplayName("两步 ReAct 串联：先搜开放活动，再预检生成 HITL 卡片后自动进入流式总结并退出")
    void testTwoStepReActChainWithActionConfirmCard() {
        LlmChatResponse step1Resp = LlmChatResponse.success(
                null,
                List.of(Map.of(
                        "id", "call_search_1",
                        "type", "function",
                        "function", Map.of("name", "search_open_activities", "arguments", "{\"keyword\":\"双创\"}")
                )),
                "{}"
        );
        LlmChatResponse step2Resp = LlmChatResponse.success(
                null,
                List.of(Map.of(
                        "id", "call_prep_2",
                        "type", "function",
                        "function", Map.of("name", "prepare_activity_signup", "arguments", "{\"activityId\":10}")
                )),
                "{}"
        );
        when(llmClient.chat(any(LlmChatRequest.class))).thenReturn(step1Resp, step2Resp);

        when(toolRegistry.executeTool(eq("call_search_1"), eq("search_open_activities"), anyString(), eq(101L)))
                .thenReturn(ToolExecutionRecord.builder()
                        .toolCallId("call_search_1")
                        .toolName("search_open_activities")
                        .description("检索开放活动")
                        .status("SUCCESS")
                        .resultFactJson("{\"success\":true,\"activities\":[{\"activityId\":10,\"title\":\"校园双创分享会\"}]}")
                        .executionTimeMs(12L)
                        .build());

        when(toolRegistry.executeTool(eq("call_prep_2"), eq("prepare_activity_signup"), anyString(), eq(101L)))
                .thenReturn(ToolExecutionRecord.builder()
                        .toolCallId("call_prep_2")
                        .toolName("prepare_activity_signup")
                        .description("预检活动报名")
                        .status("SUCCESS")
                        .resultFactJson("{\"success\":true,\"requiresConfirmation\":true,\"actionToken\":\"tok_abc\",\"actionType\":\"ACTIVITY_SIGNUP\",\"targetId\":10,\"targetTitle\":\"校园双创分享会\",\"summary\":\"正式报名「校园双创分享会」\",\"expiresInSeconds\":180}")
                        .executionTimeMs(18L)
                        .build());

        doAnswer(inv -> {
            LlmStreamConsumer consumer = inv.getArgument(1);
            consumer.onChunk("已为你准备好【校园双创分享会】报名确认卡片，请点击下方确认按钮完成报名。", true);
            consumer.onComplete();
            return null;
        }).when(llmClient).streamChat(any(LlmChatRequest.class), any(LlmStreamConsumer.class));

        boolean ok = agentService.runLlmAgentLoop("帮我报名双创分享会", 101L, "conv_react", new SseEmitter(60_000L));
        assertTrue(ok);

        verify(llmClient, times(2)).chat(any(LlmChatRequest.class));
        verify(llmClient, times(1)).streamChat(any(LlmChatRequest.class), any(LlmStreamConsumer.class));
        verify(toolRegistry, times(1)).executeTool(eq("call_search_1"), eq("search_open_activities"), anyString(), eq(101L));
        verify(toolRegistry, times(1)).executeTool(eq("call_prep_2"), eq("prepare_activity_signup"), anyString(), eq(101L));

        assertEquals(1.0, meterRegistry.find("campus.ai.agent.runs.total")
                .tag("action_prepared", "true").counter().count());
    }

    @Test
    @DisplayName("防死循环保护：模型连续两次发出完全相同的工具调用时跳过重复执行并退出循环")
    void testDuplicateToolSignatureGuardPreventsInfiniteLoop() {
        LlmChatResponse dupStep = LlmChatResponse.success(
                null,
                List.of(Map.of(
                        "id", "call_dup",
                        "type", "function",
                        "function", Map.of("name", "search_open_activities", "arguments", "{\"keyword\":\"志愿\"}")
                )),
                "{}"
        );
        when(llmClient.chat(any(LlmChatRequest.class))).thenReturn(dupStep, dupStep);

        when(toolRegistry.executeTool(anyString(), eq("search_open_activities"), anyString(), eq(101L)))
                .thenReturn(ToolExecutionRecord.builder()
                        .toolCallId("call_dup")
                        .toolName("search_open_activities")
                        .description("检索开放活动")
                        .status("SUCCESS")
                        .resultFactJson("{\"success\":true,\"activities\":[]}")
                        .executionTimeMs(8L)
                        .build());

        doAnswer(inv -> {
            LlmStreamConsumer consumer = inv.getArgument(1);
            consumer.onChunk("当前暂未检索到匹配的志愿活动。", true);
            consumer.onComplete();
            return null;
        }).when(llmClient).streamChat(any(LlmChatRequest.class), any(LlmStreamConsumer.class));

        boolean ok = agentService.runLlmAgentLoop("有哪些志愿活动", 101L, "conv_dup", new SseEmitter(60_000L));
        assertTrue(ok);

        // 仅执行 1 次工具，第二次重复签名被拦截，并提前终止 ReAct 循环
        verify(toolRegistry, times(1)).executeTool(anyString(), eq("search_open_activities"), anyString(), eq(101L));
        verify(llmClient, times(2)).chat(any(LlmChatRequest.class));
        verify(llmClient, times(1)).streamChat(any(LlmChatRequest.class), any(LlmStreamConsumer.class));
    }

    @Test
    @DisplayName("最大步数熔断：达到 maxSteps=2 上限后自动结束工具循环并进入最终流式总结")
    void testMaxStepsHardCapExitsToFinalSynthesis() {
        aiConfig.getAgent().setMaxSteps(2);
        LlmChatResponse step1 = LlmChatResponse.success(
                null,
                List.of(Map.of(
                        "id", "call_1",
                        "type", "function",
                        "function", Map.of("name", "search_open_activities", "arguments", "{\"keyword\":\"A\"}")
                )),
                "{}"
        );
        LlmChatResponse step2 = LlmChatResponse.success(
                null,
                List.of(Map.of(
                        "id", "call_2",
                        "type", "function",
                        "function", Map.of("name", "search_mall_gifts", "arguments", "{\"keyword\":\"B\"}")
                )),
                "{}"
        );
        when(llmClient.chat(any(LlmChatRequest.class))).thenReturn(step1, step2);
        when(toolRegistry.executeTool(anyString(), anyString(), anyString(), eq(101L)))
                .thenReturn(ToolExecutionRecord.builder()
                        .toolCallId("c")
                        .toolName("search_open_activities")
                        .status("SUCCESS")
                        .resultFactJson("{\"success\":true}")
                        .executionTimeMs(5L)
                        .build());

        doAnswer(inv -> {
            LlmStreamConsumer consumer = inv.getArgument(1);
            consumer.onChunk("已汇总前两步查询结果。", true);
            consumer.onComplete();
            return null;
        }).when(llmClient).streamChat(any(LlmChatRequest.class), any(LlmStreamConsumer.class));

        boolean ok = agentService.runLlmAgentLoop("帮我查活动和礼品", 101L, "conv_cap", new SseEmitter(60_000L));
        assertTrue(ok);

        verify(llmClient, times(2)).chat(any(LlmChatRequest.class));
        verify(toolRegistry, times(2)).executeTool(anyString(), anyString(), anyString(), eq(101L));
        verify(llmClient, times(1)).streamChat(any(LlmChatRequest.class), any(LlmStreamConsumer.class));
        assertEquals(1.0, meterRegistry.find("campus.ai.agent.runs.total")
                .tag("action_prepared", "false").counter().count());
    }

    @Test
    @DisplayName("防幻觉纠偏：Step 1 绕过工具直接编造商城礼品时强制进入 Step 2 调用真实工具")
    void testUngroundedCatalogHallucinationTriggersCorrectiveToolStep() {
        LlmChatResponse hallucinatedStep1 = LlmChatResponse.success(
                "商城有定制笔记本（150分）和定制保温杯（500分）。",
                List.of(),
                "{}"
        );
        LlmChatResponse groundedStep2 = LlmChatResponse.success(
                null,
                List.of(Map.of(
                        "id", "call_gifts",
                        "type", "function",
                        "function", Map.of("name", "search_mall_gifts", "arguments", "{\"onlyInStock\":true}")
                )),
                "{}"
        );
        LlmChatResponse finalStep3 = LlmChatResponse.success(
                "当前商城可兑换礼品为【校园定制环保帆布袋】（50积分，库存107件）。",
                List.of(),
                "{}"
        );
        when(llmClient.chat(any(LlmChatRequest.class))).thenReturn(hallucinatedStep1, groundedStep2, finalStep3);
        when(toolRegistry.executeTool(eq("call_gifts"), eq("search_mall_gifts"), anyString(), eq(101L)))
                .thenReturn(ToolExecutionRecord.builder()
                        .toolCallId("call_gifts")
                        .toolName("search_mall_gifts")
                        .description("检索积分商城在架礼品")
                        .status("SUCCESS")
                        .resultFactJson("{\"success\":true,\"gifts\":[{\"giftId\":1,\"name\":\"校园定制环保帆布袋\",\"pointsRequired\":50,\"stock\":107}],\"returnedCount\":1}")
                        .executionTimeMs(9L)
                        .build());

        boolean ok = agentService.runLlmAgentLoop(
                "商城里有哪些有库存的礼品可以兑换？", 101L, "conv_guard_gift", new SseEmitter(60_000L));
        assertTrue(ok);

        verify(llmClient, times(3)).chat(any(LlmChatRequest.class));
        verify(toolRegistry, times(1)).executeTool(eq("call_gifts"), eq("search_mall_gifts"), anyString(), eq(101L));
        verify(llmClient, never()).streamChat(any(LlmChatRequest.class), any(LlmStreamConsumer.class));
    }

    @Test
    @DisplayName("Stage 4.5: 主通道 Step 1 返回 429 时自动切到备用通道完成 Function Calling 并记录 failover 指标")
    void testPrimary429FailoverToSecondaryClientInReActStep() {
        LlmClient failoverClient = mock(LlmClient.class);
        when(failoverClient.getProvider()).thenReturn("siliconflow");
        when(failoverClient.isAvailable()).thenReturn(true);
        when(llmClientFactory.getFailoverClient()).thenReturn(Optional.of(failoverClient));
        when(llmClientFactory.resolveModelName(llmClient)).thenReturn("SenseNova-6.8-Flash-Lite");
        when(llmClientFactory.resolveModelName(failoverClient)).thenReturn("Qwen/Qwen2.5-7B-Instruct");

        when(llmClient.chat(any(LlmChatRequest.class)))
                .thenReturn(LlmChatResponse.failure(429, "{\"error\":\"rate_limit_error\"}"));

        LlmChatResponse fbStep1 = LlmChatResponse.success(
                null,
                List.of(Map.of(
                        "id", "call_fb_gifts",
                        "type", "function",
                        "function", Map.of("name", "search_mall_gifts", "arguments", "{\"keyword\":\"保温杯\"}")
                )),
                "{}"
        );
        LlmChatResponse fbStep2 = LlmChatResponse.success(
                null,
                List.of(Map.of(
                        "id", "call_fb_prep",
                        "type", "function",
                        "function", Map.of("name", "prepare_gift_exchange", "arguments", "{\"giftId\":2,\"quantity\":1}")
                )),
                "{}"
        );
        when(failoverClient.chat(any(LlmChatRequest.class))).thenReturn(fbStep1, fbStep2);

        when(toolRegistry.executeTool(eq("call_fb_gifts"), eq("search_mall_gifts"), anyString(), eq(101L)))
                .thenReturn(ToolExecutionRecord.builder()
                        .toolCallId("call_fb_gifts")
                        .toolName("search_mall_gifts")
                        .description("检索礼品")
                        .status("SUCCESS")
                        .resultFactJson("{\"success\":true,\"gifts\":[{\"giftId\":2,\"name\":\"高档磨砂双层保温杯\",\"pointsRequired\":120,\"stock\":59}]}")
                        .executionTimeMs(10L)
                        .build());

        when(toolRegistry.executeTool(eq("call_fb_prep"), eq("prepare_gift_exchange"), anyString(), eq(101L)))
                .thenReturn(ToolExecutionRecord.builder()
                        .toolCallId("call_fb_prep")
                        .toolName("prepare_gift_exchange")
                        .description("预检礼品兑换")
                        .status("SUCCESS")
                        .resultFactJson("{\"success\":true,\"requiresConfirmation\":true,\"actionToken\":\"tok_fb_gift\",\"actionType\":\"GIFT_EXCHANGE\",\"targetId\":2,\"targetTitle\":\"高档磨砂双层保温杯\",\"summary\":\"兑换「高档磨砂双层保温杯」x1 件\",\"expiresInSeconds\":180}")
                        .executionTimeMs(12L)
                        .build());

        doAnswer(inv -> {
            LlmStreamConsumer consumer = inv.getArgument(1);
            consumer.onChunk("已通过备用通道为你生成兑换确认卡片。", true);
            consumer.onComplete();
            return null;
        }).when(failoverClient).streamChat(any(LlmChatRequest.class), any(LlmStreamConsumer.class));

        boolean ok = agentService.runLlmAgentLoop("帮我兑换1件高档磨砂双层保温杯", 101L, "conv_fb_429", new SseEmitter(60_000L));
        assertTrue(ok);

        verify(llmClient, times(1)).chat(any(LlmChatRequest.class));
        verify(llmClient, never()).streamChat(any(LlmChatRequest.class), any(LlmStreamConsumer.class));
        verify(failoverClient, times(2)).chat(argThat(req -> "Qwen/Qwen2.5-7B-Instruct".equals(req.model())));
        verify(failoverClient, times(1)).streamChat(argThat(req -> "Qwen/Qwen2.5-7B-Instruct".equals(req.model())), any());
        assertEquals(1.0, meterRegistry.find("campus.ai.fallback.total")
                .tag("reason", "primary_rate_limited_failover").counter().count());
    }

    @Test
    @DisplayName("Stage 4.5: 最终流式阶段首字前 429 自动切换备用通道；已开始推流则严禁中途换模型")
    void testFinalStreamFailoverBeforeFirstTokenAndNoMidStreamSwitch() {
        LlmClient failoverClient = mock(LlmClient.class);
        when(failoverClient.getProvider()).thenReturn("siliconflow");
        when(failoverClient.isAvailable()).thenReturn(true);
        when(llmClientFactory.getFailoverClient()).thenReturn(Optional.of(failoverClient));
        when(llmClientFactory.resolveModelName(llmClient)).thenReturn("SenseNova-6.8-Flash-Lite");
        when(llmClientFactory.resolveModelName(failoverClient)).thenReturn("Qwen/Qwen2.5-7B-Instruct");

        LlmChatResponse step1 = LlmChatResponse.success(
                null,
                List.of(Map.of(
                        "id", "call_s1",
                        "type", "function",
                        "function", Map.of("name", "search_mall_gifts", "arguments", "{}")
                )),
                "{}"
        );
        when(llmClient.chat(any(LlmChatRequest.class))).thenReturn(step1);
        when(toolRegistry.executeTool(anyString(), eq("search_mall_gifts"), anyString(), eq(101L)))
                .thenReturn(ToolExecutionRecord.builder()
                        .toolCallId("call_s1")
                        .toolName("search_mall_gifts")
                        .status("SUCCESS")
                        .resultFactJson("{\"success\":true,\"gifts\":[]}")
                        .executionTimeMs(5L)
                        .build());

        // Case A: 首字前返回 HTTP 429 -> 切换到备用通道重试成功
        doAnswer(inv -> {
            LlmStreamConsumer consumer = inv.getArgument(1);
            consumer.onError(new RuntimeException("LLM stream returned HTTP 429"));
            return null;
        }).when(llmClient).streamChat(any(LlmChatRequest.class), any(LlmStreamConsumer.class));

        doAnswer(inv -> {
            LlmStreamConsumer consumer = inv.getArgument(1);
            consumer.onChunk("备用通道流式回答成功。", true);
            consumer.onComplete();
            return null;
        }).when(failoverClient).streamChat(any(LlmChatRequest.class), any(LlmStreamConsumer.class));

        assertTrue(agentService.runLlmAgentLoop("有哪些礼品", 101L, "conv_stream_fb", new SseEmitter(60_000L)));
        verify(failoverClient, times(1)).streamChat(any(), any());
        assertEquals(1.0, meterRegistry.find("campus.ai.fallback.total")
                .tag("reason", "primary_rate_limited_failover").counter().count());

        // Case B: 主通道已推流部分文本后再报错 -> 严禁切换到备用通道
        reset(llmClient, failoverClient);
        when(llmClient.getProvider()).thenReturn("sensenova");
        when(llmClient.isAvailable()).thenReturn(true);
        when(failoverClient.getProvider()).thenReturn("siliconflow");
        when(failoverClient.isAvailable()).thenReturn(true);
        when(llmClientFactory.getFailoverClient()).thenReturn(Optional.of(failoverClient));
        when(llmClient.chat(any(LlmChatRequest.class))).thenReturn(step1);
        doAnswer(inv -> {
            LlmStreamConsumer consumer = inv.getArgument(1);
            consumer.onChunk("部分正文", false);
            consumer.onError(new RuntimeException("LLM stream returned HTTP 429"));
            return null;
        }).when(llmClient).streamChat(any(LlmChatRequest.class), any(LlmStreamConsumer.class));

        assertTrue(agentService.runLlmAgentLoop("有哪些礼品", 101L, "conv_mid_stream", new SseEmitter(60_000L)));
        verify(failoverClient, never()).streamChat(any(), any());
    }

    @Test
    @DisplayName("Stage 4.5: LOCAL_AGENT 收到写操作请求时输出自助降级指引，不再误查知识库并拒答")
    void testLocalAgentActionFallbackProvidesSelfServiceGuidance() {
        agentService.streamLocalAgentAnswer(new SseEmitter(60_000L), "帮我兑换1件高档磨砂双层保温杯", 101L, "conv_action_fb");

        verify(toolRegistry, never()).executeTool(anyString(), eq("search_platform_knowledge"), anyString(), any());
        verify(aiMessageService, times(1)).saveMessage(
                eq(101L),
                eq("conv_action_fb"),
                eq("assistant"),
                argThat(msg -> msg.contains("积分商城") && msg.contains("降级")),
                eq("LOCAL_AGENT"),
                isNull()
        );
    }
}
