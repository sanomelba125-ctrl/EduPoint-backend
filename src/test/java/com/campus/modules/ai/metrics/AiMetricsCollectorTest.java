package com.campus.modules.ai.metrics;

import com.campus.modules.ai.client.dto.LlmTokenUsage;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("Day 1: AiMetricsCollector Prometheus 指标采集单测")
class AiMetricsCollectorTest {

    private SimpleMeterRegistry registry;
    private AiMetricsCollector collector;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        collector = new AiMetricsCollector(registry);
    }

    @Test
    @DisplayName("准确记录路由请求、TTFT、LLM 耗时与 Token 消耗（含真实与估算）")
    void shouldRecordLlmAndTokenMetrics() {
        collector.recordRequest("llm_agent");
        collector.recordTtft("sensenova", "SenseNova-6.8-Flash-Lite", 185);
        collector.recordLlmDuration("sensenova", "SenseNova-6.8-Flash-Lite", "round1", true, 320);
        collector.recordTokenUsage("sensenova", "SenseNova-6.8-Flash-Lite", LlmTokenUsage.actual(120, 45, 165));
        collector.recordTokenUsage("sensenova", "SenseNova-6.8-Flash-Lite", LlmTokenUsage.estimated(100, 50));

        Counter reqCounter = registry.find("campus.ai.request.total").tag("route", "llm_agent").counter();
        assertNotNull(reqCounter);
        assertEquals(1.0, reqCounter.count());

        Timer ttftTimer = registry.find("campus.ai.llm.ttft").tag("provider", "sensenova").timer();
        assertNotNull(ttftTimer);
        assertEquals(1L, ttftTimer.count());
        assertEquals(185.0, ttftTimer.totalTime(TimeUnit.MILLISECONDS), 0.1);

        Timer round1Timer = registry.find("campus.ai.llm.duration").tag("round", "round1").tag("status", "success").timer();
        assertNotNull(round1Timer);
        assertEquals(1L, round1Timer.count());

        Counter actualPrompt = registry.find("campus.ai.llm.tokens")
                .tag("type", "prompt").tag("source", "actual").counter();
        Counter estimatedCompletion = registry.find("campus.ai.llm.tokens")
                .tag("type", "completion").tag("source", "estimated").counter();
        assertNotNull(actualPrompt);
        assertNotNull(estimatedCompletion);
        assertEquals(120.0, actualPrompt.count());
        assertEquals(30.0, estimatedCompletion.count());
    }

    @Test
    @DisplayName("准确记录工具执行、降级、安全拦截、记忆操作及空标签兜底")
    void shouldRecordToolGuardFallbackAndMemoryMetrics() {
        collector.recordToolExecution("search_platform_knowledge", "SUCCESS", 18);
        collector.recordToolExecution("query_my_points", "FAILED", 5);
        collector.recordFallback("round1_failed");
        collector.recordGuardBlocked("INSTRUCTION_OVERRIDE");
        collector.recordMemoryOp("hit");
        collector.recordRequest(null);

        Counter failedTool = registry.find("campus.ai.tool.calls.total")
                .tag("tool", "query_my_points").tag("status", "FAILED").counter();
        assertNotNull(failedTool);
        assertEquals(1.0, failedTool.count());

        Counter fallback = registry.find("campus.ai.fallback.total").tag("reason", "round1_failed").counter();
        assertNotNull(fallback);
        assertEquals(1.0, fallback.count());

        Counter guard = registry.find("campus.ai.guard.blocked.total").tag("category", "INSTRUCTION_OVERRIDE").counter();
        assertNotNull(guard);
        assertEquals(1.0, guard.count());

        Counter memory = registry.find("campus.ai.memory.ops.total").tag("op", "hit").counter();
        assertNotNull(memory);
        assertEquals(1.0, memory.count());

        Counter unknownReq = registry.find("campus.ai.request.total").tag("route", "unknown").counter();
        assertNotNull(unknownReq);
        assertEquals(1.0, unknownReq.count());
    }
}
