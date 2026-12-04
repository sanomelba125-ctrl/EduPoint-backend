package com.campus.modules.ai.metrics;

import com.campus.modules.ai.client.dto.LlmTokenUsage;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.DistributionSummary;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

/**
 * AI 智能客服与 Agent 可观测性指标采集器（Prometheus / Micrometer）
 * 覆盖请求路由分布、LLM 首字延迟 (TTFT)、调用耗时、Token 消耗、工具执行、降级与安全拦截
 */
@Component
public class AiMetricsCollector {

    private final MeterRegistry registry;

    public AiMetricsCollector(MeterRegistry registry) {
        this.registry = registry;
    }

    /**
     * 记录请求命中路由
     */
    public void recordRequest(String route) {
        Counter.builder("campus.ai.request.total")
                .description("AI 对话请求路由分布统计")
                .tag("route", safeTag(route))
                .register(registry)
                .increment();
    }

    /**
     * 记录大模型首字到达延迟 (Time To First Token)
     */
    public void recordTtft(String provider, String model, long durationMs) {
        if (durationMs < 0) {
            return;
        }
        Timer.builder("campus.ai.llm.ttft")
                .description("大模型首字响应延迟分布 (TTFT)")
                .tag("provider", safeTag(provider))
                .tag("model", safeTag(model))
                .publishPercentiles(0.5, 0.9, 0.95, 0.99)
                .minimumExpectedValue(Duration.ofMillis(10))
                .maximumExpectedValue(Duration.ofSeconds(30))
                .register(registry)
                .record(durationMs, TimeUnit.MILLISECONDS);
    }

    /**
     * 记录大模型单轮调用耗时
     */
    public void recordLlmDuration(String provider, String model, String round, boolean success, long durationMs) {
        if (durationMs < 0) {
            return;
        }
        Timer.builder("campus.ai.llm.duration")
                .description("大模型单轮请求耗时分布")
                .tag("provider", safeTag(provider))
                .tag("model", safeTag(model))
                .tag("round", safeTag(round))
                .tag("status", success ? "success" : "failure")
                .publishPercentiles(0.5, 0.9, 0.95, 0.99)
                .minimumExpectedValue(Duration.ofMillis(10))
                .maximumExpectedValue(Duration.ofSeconds(60))
                .register(registry)
                .record(durationMs, TimeUnit.MILLISECONDS);
    }

    /**
     * 记录 Token 消耗（区分实际返回与估算）
     */
    public void recordTokenUsage(String provider, String model, LlmTokenUsage usage) {
        if (usage == null) {
            return;
        }
        String p = safeTag(provider);
        String m = safeTag(model);
        String source = usage.estimated() ? "estimated" : "actual";
        if (usage.promptTokens() > 0) {
            Counter.builder("campus.ai.llm.tokens")
                    .description("大模型 Token 消耗统计")
                    .tag("provider", p)
                    .tag("model", m)
                    .tag("type", "prompt")
                    .tag("source", source)
                    .register(registry)
                    .increment(usage.promptTokens());
        }
        if (usage.completionTokens() > 0) {
            Counter.builder("campus.ai.llm.tokens")
                    .description("大模型 Token 消耗统计")
                    .tag("provider", p)
                    .tag("model", m)
                    .tag("type", "completion")
                    .tag("source", source)
                    .register(registry)
                    .increment(usage.completionTokens());
        }
    }

    /**
     * 记录工具执行次数与耗时
     */
    public void recordToolExecution(String toolName, String status, long durationMs) {
        String t = safeTag(toolName);
        String s = safeTag(status);
        Counter.builder("campus.ai.tool.calls.total")
                .description("AI 工具调用次数统计")
                .tag("tool", t)
                .tag("status", s)
                .register(registry)
                .increment();
        if (durationMs >= 0) {
            Timer.builder("campus.ai.tool.execution")
                    .description("AI 工具执行耗时分布")
                    .tag("tool", t)
                    .tag("status", s)
                    .publishPercentiles(0.5, 0.95, 0.99)
                    .register(registry)
                    .record(durationMs, TimeUnit.MILLISECONDS);
        }
    }

    /**
     * 记录降级事件
     */
    public void recordFallback(String reason) {
        Counter.builder("campus.ai.fallback.total")
                .description("AI 链路降级次数统计")
                .tag("reason", safeTag(reason))
                .register(registry)
                .increment();
    }

    /**
     * 记录安全护栏拦截事件
     */
    public void recordGuardBlocked(String category) {
        Counter.builder("campus.ai.guard.blocked.total")
                .description("AI 输入安全护栏拦截统计")
                .tag("category", safeTag(category))
                .register(registry)
                .increment();
    }

    /**
     * 记录多轮对话记忆操作统计
     */
    public void recordMemoryOp(String op) {
        Counter.builder("campus.ai.memory.ops.total")
                .description("AI 多轮对话记忆操作统计")
                .tag("op", safeTag(op))
                .register(registry)
                .increment();
    }

    /**
     * 记录 Hybrid RAG 检索总体指标与耗时
     */
    public void recordRagRetrieval(String strategy, boolean hit, boolean refused, boolean degraded, long durationMs) {
        String outcome = refused ? "refused" : (hit ? "hit" : "miss");
        String strat = safeTag(strategy);
        Counter.builder("campus.ai.rag.retrieval.total")
                .description("Hybrid RAG 检索结果分布统计")
                .tag("strategy", strat)
                .tag("outcome", outcome)
                .tag("degraded", String.valueOf(degraded))
                .register(registry)
                .increment();
        if (durationMs >= 0) {
            Timer.builder("campus.ai.rag.retrieval.duration")
                    .description("Hybrid RAG 检索端到端耗时分布")
                    .tag("strategy", strat)
                    .publishPercentiles(0.5, 0.9, 0.95, 0.99)
                    .minimumExpectedValue(Duration.ofMillis(5))
                    .maximumExpectedValue(Duration.ofSeconds(15))
                    .register(registry)
                    .record(durationMs, TimeUnit.MILLISECONDS);
        }
    }

    /**
     * 记录 Hybrid RAG 分阶段耗时（embed / rerank / rewrite）
     */
    public void recordRagStage(String stage, boolean success, long durationMs) {
        if (durationMs < 0) {
            return;
        }
        Timer.builder("campus.ai.rag.stage.duration")
                .description("Hybrid RAG 子阶段耗时分布")
                .tag("stage", safeTag(stage))
                .tag("status", success ? "success" : "failure")
                .publishPercentiles(0.5, 0.95, 0.99)
                .register(registry)
                .record(durationMs, TimeUnit.MILLISECONDS);
    }

    /**
     * 记录多步 ReAct Agent 循环步数、工具数与是否生成待确认卡片
     */
    public void recordAgentLoop(int steps, int toolCalls, boolean actionPrepared) {
        DistributionSummary.builder("campus.ai.agent.steps")
                .description("ReAct Agent 单次对话推理步数分布")
                .tag("action_prepared", String.valueOf(actionPrepared))
                .register(registry)
                .record(Math.max(1, steps));
        Counter.builder("campus.ai.agent.runs.total")
                .description("ReAct Agent 调度运行次数统计")
                .tag("action_prepared", String.valueOf(actionPrepared))
                .tag("with_tools", String.valueOf(toolCalls > 0))
                .register(registry)
                .increment();
    }

    /**
     * 记录 HITL 待确认写操作生命周期（created / executed / cancelled / expired / failed）
     */
    public void recordActionConfirm(String actionType, String outcome) {
        Counter.builder("campus.ai.action.confirm.total")
                .description("AI HITL 动作确认执行状态统计")
                .tag("action_type", safeTag(actionType))
                .tag("outcome", safeTag(outcome))
                .register(registry)
                .increment();
    }

    /**
     * 记录标准 MCP Server JSON-RPC 2.0 请求次数与耗时
     */
    public void recordMcpRequest(String method, String status, long durationMs) {
        String m = safeTag(method);
        String s = safeTag(status);
        Counter.builder("campus.ai.mcp.requests.total")
                .description("MCP Server JSON-RPC 请求次数统计")
                .tag("method", m)
                .tag("status", s)
                .register(registry)
                .increment();
        if (durationMs >= 0) {
            Timer.builder("campus.ai.mcp.request.duration")
                    .description("MCP Server JSON-RPC 请求耗时分布")
                    .tag("method", m)
                    .tag("status", s)
                    .publishPercentiles(0.5, 0.95, 0.99)
                    .register(registry)
                    .record(durationMs, TimeUnit.MILLISECONDS);
        }
    }

    public MeterRegistry getRegistry() {
        return registry;
    }

    private String safeTag(String value) {
        return (value == null || value.isBlank()) ? "unknown" : value.trim();
    }
}
