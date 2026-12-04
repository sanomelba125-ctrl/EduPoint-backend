package com.campus.modules.ai.service.impl;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.campus.modules.ai.agent.model.ToolExecutionRecord;
import com.campus.modules.ai.agent.tool.ToolRegistry;
import com.campus.modules.ai.client.LlmClient;
import com.campus.modules.ai.client.LlmClientFactory;
import com.campus.modules.ai.client.dto.LlmChatRequest;
import com.campus.modules.ai.client.dto.LlmChatResponse;
import com.campus.modules.ai.client.dto.LlmStreamConsumer;
import com.campus.modules.ai.client.dto.LlmTokenUsage;
import com.campus.modules.ai.config.AiConfig;
import com.campus.modules.ai.metrics.AiMetricsCollector;
import com.campus.modules.ai.rag.QueryRewriter;
import com.campus.modules.ai.service.AiConversationMemoryService;
import com.campus.modules.ai.service.AiIntentClassifier;
import com.campus.modules.ai.service.AiMessageService;
import com.campus.modules.ai.service.ConversationMemoryContext;
import com.campus.modules.ai.service.LlmAgentService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 大模型 Agent 调度与工具协同执行领域服务实现
 */
@Slf4j
@Service
public class LlmAgentServiceImpl implements LlmAgentService {

    private final LlmClientFactory llmClientFactory;
    private final ToolRegistry toolRegistry;
    private final AiConfig aiConfig;
    private final AiMessageService aiMessageService;
    private final AiConversationMemoryService memoryService;
    private final AiMetricsCollector metricsCollector;
    private final QueryRewriter queryRewriter;

    public LlmAgentServiceImpl(
            LlmClientFactory llmClientFactory,
            ToolRegistry toolRegistry,
            AiConfig aiConfig,
            AiMessageService aiMessageService) {
        this(llmClientFactory, toolRegistry, aiConfig, aiMessageService, null, null, null);
    }

    public LlmAgentServiceImpl(
            LlmClientFactory llmClientFactory,
            ToolRegistry toolRegistry,
            AiConfig aiConfig,
            AiMessageService aiMessageService,
            @Nullable AiConversationMemoryService memoryService,
            @Nullable AiMetricsCollector metricsCollector) {
        this(llmClientFactory, toolRegistry, aiConfig, aiMessageService, memoryService, metricsCollector, null);
    }

    @Autowired
    public LlmAgentServiceImpl(
            LlmClientFactory llmClientFactory,
            ToolRegistry toolRegistry,
            AiConfig aiConfig,
            AiMessageService aiMessageService,
            @Nullable AiConversationMemoryService memoryService,
            @Nullable AiMetricsCollector metricsCollector,
            @Nullable QueryRewriter queryRewriter) {
        this.llmClientFactory = llmClientFactory;
        this.toolRegistry = toolRegistry;
        this.aiConfig = aiConfig;
        this.aiMessageService = aiMessageService;
        this.memoryService = memoryService;
        this.metricsCollector = metricsCollector;
        this.queryRewriter = queryRewriter;
    }

    @Override
    public boolean runLlmAgentLoop(String cleanQuestion, Long studentId, String conversationId, SseEmitter emitter) {
        LlmClient activeClient = llmClientFactory.getPrimaryClient();
        if (!activeClient.isAvailable()) {
            log.warn("当前模型客户端 [{}] 暂不可用，放弃大模型握手", activeClient.getProvider());
            recordFallback("client_unavailable");
            return false;
        }

        boolean switchedToFailover = false;
        String activeProviderTag = activeClient.getProvider().toUpperCase();
        String activeProviderLower = activeClient.getProvider().toLowerCase();
        String activeModelName = resolveModelForClient(activeClient, false);

        AiConfig.Agent agentCfg = aiConfig.getAgent();
        int maxSteps = agentCfg != null ? Math.max(1, agentCfg.getMaxSteps()) : 5;
        int maxToolCallsPerStep = agentCfg != null ? Math.max(1, agentCfg.getMaxToolCallsPerStep()) : 3;
        int maxTotalToolCalls = agentCfg != null ? Math.max(1, agentCfg.getMaxTotalToolCalls()) : 6;
        int maxContextChars = agentCfg != null ? Math.max(4000, agentCfg.getMaxContextChars()) : 24000;

        try {
            // -----------------------------------------------------------------
            // 加载多轮对话记忆 (Redis 滑动窗口 + 滚动摘要)
            // -----------------------------------------------------------------
            ConversationMemoryContext memory = memoryService != null
                    ? memoryService.loadContext(studentId, conversationId, cleanQuestion)
                    : ConversationMemoryContext.empty();

            List<Map<String, Object>> loopMessages = new ArrayList<>();
            loopMessages.add(Map.of("role", "system", "content", buildSystemPrompt(memory)));
            if (memory.recentMessages() != null && !memory.recentMessages().isEmpty()) {
                loopMessages.addAll(memory.recentMessages());
            }
            loopMessages.add(Map.of("role", "user", "content", cleanQuestion));

            Set<String> executedSignatures = new HashSet<>();
            List<ToolExecutionRecord> executedRecords = new ArrayList<>();
            JSONObject lastExecutedToolRecord = null;
            JSONObject actionConfirmPayload = null;
            int totalToolCalls = 0;
            int stepsExecuted = 0;
            long loopStartMs = System.currentTimeMillis();

            // -----------------------------------------------------------------
            // 有界多步 ReAct 循环 (最多 maxSteps 步、防死循环去重与总工具预算控制)
            // -----------------------------------------------------------------
            for (int step = 1; step <= maxSteps; step++) {
                stepsExecuted = step;
                LlmChatRequest stepRequest = new LlmChatRequest(
                        activeModelName,
                        new ArrayList<>(loopMessages),
                        toolRegistry.getPublicToolDefinitions(),
                        "auto",
                        aiConfig.getTemperature(),
                        aiConfig.getMaxTokens(),
                        aiConfig.getReasoningEffort(),
                        false
                );

                long stepStartMs = System.currentTimeMillis();
                LlmChatResponse stepResp = activeClient.chat(stepRequest);
                long stepCostMs = System.currentTimeMillis() - stepStartMs;
                recordLlmDuration(activeProviderLower, activeModelName, "step" + step, stepResp.success(), stepCostMs);
                if (stepResp.usage() != null) {
                    recordTokenUsage(activeProviderLower, activeModelName, stepResp.usage());
                }

                // 主通道发生 429 / 5xx / 超时时，且尚未下发流式正文，自动切至备用通道重试 1 次
                if (!stepResp.success() && !switchedToFailover && isFailoverEligibleStatus(stepResp.statusCode())) {
                    Optional<LlmClient> failoverOpt = llmClientFactory.getFailoverClient();
                    if (failoverOpt != null
                            && failoverOpt.isPresent()
                            && failoverOpt.get() != activeClient
                            && failoverOpt.get().isAvailable()) {
                        LlmClient fbClient = failoverOpt.get();
                        String fbReason = failoverReasonForStatus(stepResp.statusCode());
                        String primaryProvider = activeProviderLower;
                        switchedToFailover = true;
                        activeClient = fbClient;
                        activeProviderTag = activeClient.getProvider().toUpperCase();
                        activeProviderLower = activeClient.getProvider().toLowerCase();
                        activeModelName = resolveModelForClient(activeClient, true);
                        recordFallback(fbReason);
                        log.warn("【LLM Failover】主通道 [{}] Step {} 返回 {}，已自动切换备用通道 [{}:{}] 重试",
                                primaryProvider, step, stepResp.statusCode(), activeProviderLower, activeModelName);

                        LlmChatRequest retryRequest = new LlmChatRequest(
                                activeModelName,
                                new ArrayList<>(loopMessages),
                                toolRegistry.getPublicToolDefinitions(),
                                "auto",
                                aiConfig.getTemperature(),
                                aiConfig.getMaxTokens(),
                                aiConfig.getReasoningEffort(),
                                false
                        );
                        long retryStartMs = System.currentTimeMillis();
                        stepResp = activeClient.chat(retryRequest);
                        long retryCostMs = System.currentTimeMillis() - retryStartMs;
                        recordLlmDuration(activeProviderLower, activeModelName, "step" + step, stepResp.success(), retryCostMs);
                        if (stepResp.usage() != null) {
                            recordTokenUsage(activeProviderLower, activeModelName, stepResp.usage());
                        }
                    }
                }

                if (!stepResp.success()) {
                    log.warn("大模型 Step {} 握手失败: provider={}, statusCode={}, rawBody={}",
                            step, activeProviderLower, stepResp.statusCode(), stepResp.rawBody());
                    if (step == 1 && executedRecords.isEmpty()) {
                        recordFallback("round1_failed");
                        return false;
                    }
                    recordFallback("react_step_failed");
                    recordAgentLoop(stepsExecuted, totalToolCalls, actionConfirmPayload != null);
                    streamToolResultsFallback(emitter, executedRecords);
                    return true;
                }

                // 情况 A: 模型给出最终自然语言答复；若 Step 1 对实时目录/写操作请求未调工具直接回答，强制纠偏
                if (!stepResp.hasToolCalls()) {
                    if (step == 1
                            && executedRecords.isEmpty()
                            && maxSteps >= 2
                            && requiresLiveCatalogOrActionTool(cleanQuestion)) {
                        log.warn("【ReAct 防幻觉纠偏】模型未调用工具即直接回答实时目录/写操作请求，强制进入下一步调用真实工具: query='{}'", cleanQuestion);
                        loopMessages.add(Map.of(
                                "role", "user",
                                "content", "系统纠偏：你尚未调用任何工具查询实时数据库，严禁凭记忆或历史格式编造活动、礼品、库存或名额。请立即调用对应工具（search_open_activities / search_mall_gifts / prepare_activity_signup / prepare_gift_exchange）获取真实数据后再作答。"
                        ));
                        continue;
                    }
                    String directAnswer = stepResp.content();
                    if (StringUtils.hasText(directAnswer)) {
                        recordTtft(activeProviderLower, activeModelName, System.currentTimeMillis() - loopStartMs);
                        recordAgentLoop(stepsExecuted, totalToolCalls, actionConfirmPayload != null);
                        streamDirectText(emitter, directAnswer, activeProviderTag);
                        String toolCallJson = lastExecutedToolRecord != null ? lastExecutedToolRecord.toJSONString() : null;
                        aiMessageService.saveMessage(studentId, conversationId, "assistant", directAnswer, activeProviderTag, toolCallJson);
                        appendMemoryTurn(studentId, conversationId, cleanQuestion, directAnswer);
                        return true;
                    }
                    if (executedRecords.isEmpty()) {
                        recordFallback("round1_empty_answer");
                        return false;
                    }
                    recordFallback("react_empty_answer");
                    recordAgentLoop(stepsExecuted, totalToolCalls, actionConfirmPayload != null);
                    streamToolResultsFallback(emitter, executedRecords);
                    return true;
                }

                // 情况 B: 执行本轮 Function Calling 工具调用
                List<Map<String, Object>> toolCalls = stepResp.toolCalls();
                int stepLimit = Math.min(toolCalls.size(), maxToolCallsPerStep);
                log.info("【ReAct Step {} 触发工具调用】下发工具数: {}，本轮上限: {}，累计已执行: {}",
                        step, toolCalls.size(), stepLimit, totalToolCalls);

                Map<String, Object> assistantMsg = new HashMap<>();
                assistantMsg.put("role", "assistant");
                assistantMsg.put("tool_calls", toolCalls);
                loopMessages.add(assistantMsg);

                int executedInStep = 0;
                boolean hitActionConfirm = false;

                for (int i = 0; i < stepLimit; i++) {
                    Map<String, Object> tc = toolCalls.get(i);
                    String callId = (String) tc.get("id");
                    Map<?, ?> func = (Map<?, ?>) tc.get("function");
                    String funcName = func != null ? (String) func.get("name") : "";
                    String argsStr = func != null ? (String) func.get("arguments") : "{}";

                    if (!toolRegistry.isPublicTool(funcName)) {
                        log.warn("【安全拦截】大模型试图调用非公开工具: {}，已拒绝", funcName);
                        loopMessages.add(Map.of(
                                "role", "tool",
                                "tool_call_id", callId,
                                "name", funcName,
                                "content", "{\"success\":false,\"error\":\"该工具为个人隐私查询工具，已由本地安全隔离处理\"}"
                        ));
                        continue;
                    }

                    if (totalToolCalls >= maxTotalToolCalls) {
                        loopMessages.add(Map.of(
                                "role", "tool",
                                "tool_call_id", callId,
                                "name", funcName,
                                "content", "{\"success\":false,\"error\":\"已达到单次对话工具调用次数上限，请基于已有结果直接回复用户\"}"
                        ));
                        continue;
                    }

                    String effectiveArgsStr = maybeRewriteKnowledgeToolArgs(funcName, argsStr, memory);
                    String signature = funcName + ":" + normalizeArgsForSignature(effectiveArgsStr);
                    if (executedSignatures.contains(signature)) {
                        log.info("【ReAct 防死循环拦截】跳过重复工具调用: {}", signature);
                        loopMessages.add(Map.of(
                                "role", "tool",
                                "tool_call_id", callId,
                                "name", funcName,
                                "content", "{\"success\":false,\"error\":\"已执行过相同参数的工具调用，请勿重复调用，请基于已有结果直接回复用户\"}"
                        ));
                        continue;
                    }

                    executedSignatures.add(signature);
                    totalToolCalls++;
                    executedInStep++;

                    JSONObject startEvent = new JSONObject();
                    startEvent.put("toolCallId", callId);
                    startEvent.put("toolName", funcName);
                    startEvent.put("status", "CALLING");
                    startEvent.put("arguments", argsStr);
                    sendChunk(emitter, "", false, "TOOL_AGENT", startEvent);

                    ToolExecutionRecord record = toolRegistry.executeTool(callId, funcName, effectiveArgsStr, studentId);
                    executedRecords.add(record);

                    JSONObject doneEvent = new JSONObject();
                    doneEvent.put("toolCallId", callId);
                    doneEvent.put("toolName", funcName);
                    doneEvent.put("status", record.getStatus());
                    doneEvent.put("description", record.getDescription());
                    doneEvent.put("arguments", effectiveArgsStr);
                    doneEvent.put("resultFactJson", record.getResultFactJson());
                    doneEvent.put("executionTimeMs", record.getExecutionTimeMs());
                    sendChunk(emitter, "", false, "TOOL_AGENT", doneEvent);

                    lastExecutedToolRecord = doneEvent;

                    Map<String, Object> toolMsg = new HashMap<>();
                    toolMsg.put("role", "tool");
                    toolMsg.put("tool_call_id", callId);
                    toolMsg.put("name", funcName);
                    toolMsg.put("content", record.getResultFactJson());
                    loopMessages.add(toolMsg);

                    JSONObject confirmCard = maybeBuildActionConfirm(record);
                    if (confirmCard != null) {
                        actionConfirmPayload = confirmCard;
                        hitActionConfirm = true;
                        sendChunk(emitter, "", false, "ACTION_CONFIRM", null, confirmCard);
                    }
                }

                if (hitActionConfirm
                        || totalToolCalls >= maxTotalToolCalls
                        || executedInStep == 0
                        || estimateMessageChars(loopMessages) >= maxContextChars) {
                    break;
                }
            }

            // -----------------------------------------------------------------
            // 最终流式总结阶段：基于全链路 Fact JSON 组织最终自然语言回复 (stream = true)
            // -----------------------------------------------------------------
            LlmChatRequest finalRequest = new LlmChatRequest(
                    activeModelName,
                    loopMessages,
                    null,
                    null,
                    aiConfig.getTemperature(),
                    aiConfig.getMaxTokens(),
                    aiConfig.getReasoningEffort(),
                    true
            );

            StringBuilder fullAnswerBuilder = new StringBuilder();
            AtomicBoolean streamSuccess = new AtomicBoolean(true);
            AtomicBoolean firstTokenRecorded = new AtomicBoolean(false);
            AtomicReference<LlmTokenUsage> streamUsage = new AtomicReference<>();
            AtomicReference<Throwable> streamError = new AtomicReference<>();
            long finalStartMs = System.currentTimeMillis();

            invokeStreamChat(activeClient, finalRequest, emitter, activeProviderLower, activeProviderTag,
                    activeModelName, finalStartMs, fullAnswerBuilder, streamSuccess, firstTokenRecorded, streamUsage, streamError);

            long finalCostMs = System.currentTimeMillis() - finalStartMs;
            boolean finalOk = streamSuccess.get() && fullAnswerBuilder.length() > 0;
            recordLlmDuration(activeProviderLower, activeModelName, "final", finalOk, finalCostMs);

            // 首字尚未推送前遭遇 429/5xx/超时：安全切换到备用通道重试 1 次；若已推流则严禁中途换模型
            if (!finalOk
                    && !firstTokenRecorded.get()
                    && fullAnswerBuilder.length() == 0
                    && !switchedToFailover
                    && isFailoverEligibleThrowable(streamError.get())) {
                Optional<LlmClient> failoverOpt = llmClientFactory.getFailoverClient();
                if (failoverOpt != null
                        && failoverOpt.isPresent()
                        && failoverOpt.get() != activeClient
                        && failoverOpt.get().isAvailable()) {
                    LlmClient fbClient = failoverOpt.get();
                    String fbReason = isRateLimitThrowable(streamError.get())
                            ? "primary_rate_limited_failover"
                            : "primary_upstream_error_failover";
                    String primaryProvider = activeProviderLower;
                    switchedToFailover = true;
                    activeClient = fbClient;
                    activeProviderTag = activeClient.getProvider().toUpperCase();
                    activeProviderLower = activeClient.getProvider().toLowerCase();
                    activeModelName = resolveModelForClient(activeClient, true);
                    recordFallback(fbReason);
                    log.warn("【LLM Failover】主通道 [{}] 最终流式阶段首字前异常 ({})，已切换备用通道 [{}:{}] 重试",
                            primaryProvider,
                            streamError.get() != null ? streamError.get().getMessage() : "unknown",
                            activeProviderLower,
                            activeModelName);

                    streamSuccess.set(true);
                    streamUsage.set(null);
                    streamError.set(null);
                    finalStartMs = System.currentTimeMillis();
                    LlmChatRequest retryFinalRequest = new LlmChatRequest(
                            activeModelName,
                            loopMessages,
                            null,
                            null,
                            aiConfig.getTemperature(),
                            aiConfig.getMaxTokens(),
                            aiConfig.getReasoningEffort(),
                            true
                    );
                    invokeStreamChat(activeClient, retryFinalRequest, emitter, activeProviderLower, activeProviderTag,
                            activeModelName, finalStartMs, fullAnswerBuilder, streamSuccess, firstTokenRecorded, streamUsage, streamError);
                    finalCostMs = System.currentTimeMillis() - finalStartMs;
                    finalOk = streamSuccess.get() && fullAnswerBuilder.length() > 0;
                    recordLlmDuration(activeProviderLower, activeModelName, "final", finalOk, finalCostMs);
                }
            }

            recordAgentLoop(stepsExecuted, totalToolCalls, actionConfirmPayload != null);

            if (!finalOk) {
                log.warn("最终流式阶段未生成有效文本，使用本地模板展示已查事实");
                recordFallback("round2_stream_failed");
                streamToolResultsFallback(emitter, executedRecords);
                return true;
            }

            LlmTokenUsage effectiveUsage = streamUsage.get();
            if (effectiveUsage == null) {
                effectiveUsage = LlmTokenUsage.estimated(estimateMessageChars(loopMessages), fullAnswerBuilder.length());
            }
            recordTokenUsage(activeProviderLower, activeModelName, effectiveUsage);

            String finalAnswer = fullAnswerBuilder.toString();
            String toolCallJson = lastExecutedToolRecord != null ? lastExecutedToolRecord.toJSONString() : null;
            aiMessageService.saveMessage(studentId, conversationId, "assistant", finalAnswer, activeProviderTag, toolCallJson);
            appendMemoryTurn(studentId, conversationId, cleanQuestion, finalAnswer);

            return true;
        } catch (Exception e) {
            log.error("执行大模型 Agent 循环时发生异常: {}", e.getMessage(), e);
            recordFallback("loop_exception");
            return false;
        }
    }

    private void invokeStreamChat(
            LlmClient client,
            LlmChatRequest request,
            SseEmitter emitter,
            String providerLower,
            String providerTag,
            String modelName,
            long finalStartMs,
            StringBuilder fullAnswerBuilder,
            AtomicBoolean streamSuccess,
            AtomicBoolean firstTokenRecorded,
            AtomicReference<LlmTokenUsage> streamUsage,
            AtomicReference<Throwable> streamError) {
        client.streamChat(request, new LlmStreamConsumer() {
            @Override
            public void onChunk(String deltaText, boolean finish) {
                if (StringUtils.hasText(deltaText)) {
                    if (firstTokenRecorded.compareAndSet(false, true)) {
                        recordTtft(providerLower, modelName, System.currentTimeMillis() - finalStartMs);
                    }
                    fullAnswerBuilder.append(deltaText);
                    sendChunk(emitter, deltaText, finish, providerTag, null);
                }
            }

            @Override
            public void onUsage(LlmTokenUsage usage) {
                if (usage != null) {
                    streamUsage.set(usage);
                }
            }

            @Override
            public void onError(Throwable throwable) {
                log.warn("大模型最终流式总结返回异常: {}，评估是否可故障转移或降级",
                        throwable != null ? throwable.getMessage() : "unknown");
                streamError.set(throwable);
                streamSuccess.set(false);
            }

            @Override
            public void onComplete() {
                log.debug("大模型最终流式总结完成");
            }
        });
    }

    private String resolveModelForClient(LlmClient target, boolean isFailover) {
        if (llmClientFactory != null) {
            String resolved = llmClientFactory.resolveModelName(target);
            if (StringUtils.hasText(resolved)) {
                return resolved;
            }
        }
        if (isFailover && aiConfig.getFallback() != null && StringUtils.hasText(aiConfig.getFallback().getModel())) {
            return aiConfig.getFallback().getModel().trim();
        }
        return aiConfig.getModel();
    }

    private boolean isFailoverEligibleStatus(int statusCode) {
        return statusCode == 429 || statusCode >= 500 || statusCode <= 0;
    }

    private String failoverReasonForStatus(int statusCode) {
        return statusCode == 429 ? "primary_rate_limited_failover" : "primary_upstream_error_failover";
    }

    private boolean isFailoverEligibleThrowable(Throwable throwable) {
        if (throwable == null) {
            return false;
        }
        if (throwable instanceof java.io.IOException) {
            return true;
        }
        String msg = throwable.getMessage();
        if (!StringUtils.hasText(msg)) {
            return false;
        }
        String lower = msg.toLowerCase();
        return lower.contains("429")
                || lower.contains("rate_limit")
                || lower.contains("http 5")
                || lower.contains("timeout")
                || lower.contains("timed out")
                || lower.contains("connect");
    }

    private boolean isRateLimitThrowable(Throwable throwable) {
        if (throwable == null || !StringUtils.hasText(throwable.getMessage())) {
            return false;
        }
        String lower = throwable.getMessage().toLowerCase();
        return lower.contains("429") || lower.contains("rate_limit");
    }

    @Override
    public void streamLocalAgentAnswer(SseEmitter emitter, String question, Long studentId, String conversationId) {
        // 意图分流的唯一依据是 isPersonalQuery（2026-10-30 统一）：
        // 本方法有两条调用来源——① 入口判定为个人查询时直接调用；② 大模型不可用时的兜底。
        // 兜底时若仍按 detectPersonalIntent 决定，只要句子里出现「活动」「礼品」就会被答成
        // 个人台账：「活动报名时间」会返回「我的活动」列表，「礼品核销有效期」会返回我的订单。
        // 旧实现还额外用 isHowTo 兜规则咨询，同样属于「两处路由各写一套」的隐患，一并收敛。
        AiIntentClassifier.Intent intent = AiIntentClassifier.isPersonalQuery(question)
                ? AiIntentClassifier.detectPersonalIntent(question)
                : AiIntentClassifier.Intent.KNOWLEDGE;

        if (studentId == null && intent != AiIntentClassifier.Intent.KNOWLEDGE) {
            String loginNotice = """
                    同学你好！你咨询的内容涉及**个人私有业务数据**（如个人积分、兑换订单、活动报名或荣誉证书）。

                    ⚠️ **登录提示**：当前未检测到你的学生登录凭据，请前往【个人中心】完成账号登录，登录后小智即可为你实时查询个人专属数据！""";
            streamDirectText(emitter, loginNotice, "LOCAL_AGENT");
            aiMessageService.saveMessage(studentId, conversationId, "assistant", loginNotice, "LOCAL_AGENT", null);
            return;
        }

        String answer;
        JSONObject toolEvent = null;

        if (intent == AiIntentClassifier.Intent.POINTS) {
            ToolExecutionRecord record = toolRegistry.executeTool("local_pts_" + System.currentTimeMillis(),
                    "query_my_points", "{\"limit\": 5}", studentId);
            emitToolProgress(emitter, record);
            answer = buildPointsAnswer(record);
            toolEvent = toToolEvent(record);
        } else if (intent == AiIntentClassifier.Intent.ORDERS) {
            ToolExecutionRecord record = toolRegistry.executeTool("local_ord_" + System.currentTimeMillis(),
                    "query_my_orders", "{\"limit\": 5}", studentId);
            emitToolProgress(emitter, record);
            answer = buildOrdersAnswer(record);
            toolEvent = toToolEvent(record);
        } else if (intent == AiIntentClassifier.Intent.ACTIVITIES) {
            ToolExecutionRecord record = toolRegistry.executeTool("local_act_" + System.currentTimeMillis(),
                    "query_my_activities", "{\"limit\": 5}", studentId);
            emitToolProgress(emitter, record);
            answer = buildActivitiesAnswer(record);
            toolEvent = toToolEvent(record);
        } else if (intent == AiIntentClassifier.Intent.CERTIFICATES) {
            ToolExecutionRecord record = toolRegistry.executeTool("local_cert_" + System.currentTimeMillis(),
                    "query_my_certificates", "{\"limit\": 5}", studentId);
            emitToolProgress(emitter, record);
            answer = buildCertificatesAnswer(record);
            toolEvent = toToolEvent(record);
        } else if (AiIntentClassifier.isActionRequest(question)) {
            answer = buildActionFallbackAnswer(question);
        } else {
            String effectiveQuestion = question;
            if (queryRewriter != null && memoryService != null && QueryRewriter.needsRewrite(question)) {
                ConversationMemoryContext memory = memoryService.loadContext(studentId, conversationId, question);
                effectiveQuestion = queryRewriter.rewrite(question, memory);
            }
            JSONObject args = new JSONObject();
            args.put("keyword", effectiveQuestion);
            ToolExecutionRecord record = toolRegistry.executeTool("local_qa_" + System.currentTimeMillis(),
                    "search_platform_knowledge", args.toJSONString(), studentId);
            emitToolProgress(emitter, record);
            answer = buildKnowledgeAnswer(record, question);
            toolEvent = toToolEvent(record);
        }

        streamDirectText(emitter, answer, "LOCAL_AGENT");

        String toolCallJson = toolEvent != null ? toolEvent.toJSONString() : null;
        aiMessageService.saveMessage(studentId, conversationId, "assistant", answer, "LOCAL_AGENT", toolCallJson);
        String memoryAssistantContent = intent == AiIntentClassifier.Intent.KNOWLEDGE
                ? answer
                : AiConversationMemoryServiceImpl.LOCAL_AGENT_REDACTED_PLACEHOLDER;
        appendMemoryTurn(studentId, conversationId, question, memoryAssistantContent);
    }

    private void streamToolResultsFallback(SseEmitter emitter, List<ToolExecutionRecord> records) {
        if (records == null || records.isEmpty()) {
            streamDirectText(emitter, "暂时无法组织回答，请稍后重试或联系管理员。", "LOCAL_AGENT");
            return;
        }

        StringBuilder sb = new StringBuilder();
        sb.append("【系统提示】AI 模型响应超时或中断，以下为已查询到的实时业务事实数据：\n\n");
        for (ToolExecutionRecord record : records) {
            if ("SUCCESS".equals(record.getStatus()) && record.getResultFactJson() != null) {
                try {
                    JSONObject json = JSON.parseObject(record.getResultFactJson());
                    if (json.getBooleanValue("success")) {
                        sb.append("📋 **").append(record.getDescription()).append("**\n");
                        sb.append("```json\n").append(json.toJSONString()).append("\n```\n\n");
                    }
                } catch (Exception e) {
                    log.warn("解析降级展示 Fact JSON 异常: {}", e.getMessage());
                    sb.append("📋 ").append(record.getDescription()).append(": ").append(record.getResultFactJson()).append("\n\n");
                }
            }
        }
        sb.append("如需更详细的解读，请稍后重试。");
        streamDirectText(emitter, sb.toString(), "LOCAL_AGENT");
    }

    private JSONObject toToolEvent(ToolExecutionRecord record) {
        if (record == null) return null;
        JSONObject event = new JSONObject();
        event.put("toolCallId", record.getToolCallId());
        event.put("toolName", record.getToolName());
        event.put("description", record.getDescription());
        event.put("status", record.getStatus());
        event.put("arguments", record.getArgumentsJson());
        event.put("resultFactJson", record.getResultFactJson());
        event.put("executionTimeMs", record.getExecutionTimeMs());
        return event;
    }

    private void emitToolProgress(SseEmitter emitter, ToolExecutionRecord record) {
        if (record == null) return;
        JSONObject event = toToolEvent(record);
        sendChunk(emitter, "", false, "TOOL_AGENT", event);
        sleep(50);
    }

    private String buildPointsAnswer(ToolExecutionRecord record) {
        try {
            JSONObject json = JSON.parseObject(record.getResultFactJson());
            if (!json.getBooleanValue("success")) {
                return "【积分查询提示】" + json.getString("error");
            }
            int available = json.getIntValue("currentAvailablePoints");
            int total = json.getIntValue("historicalTotalPoints");
            JSONArray txs = json.getJSONArray("recentTransactions");

            StringBuilder sb = new StringBuilder();
            sb.append(String.format("""
                    同学你好！已为你实时查询到平台积分账户数据：

                    • **可用积分余额**：%d 积分
                    • **历史累计总积分**：%d 积分

                    """, available, total));

            if (txs != null && !txs.isEmpty()) {
                sb.append("📋 **最近收支流水记录**：\n");
                for (int i = 0; i < txs.size(); i++) {
                    JSONObject tx = txs.getJSONObject(i);
                    sb.append(String.format("%d. [%s] **%s 积分** - %s (%s)\n",
                            i + 1,
                            tx.getString("typeText"),
                            tx.getString("changePoints"),
                            tx.getString("description"),
                            tx.getString("createTime")));
                }
            } else {
                sb.append("💡 暂无最近积分流水变动记录。\n");
            }
            sb.append("\n💡 提示：积分可用于在【积分兑换商城】兑换精选文创礼品，参加校园活动现场打卡可赚取更多积分哦！");
            return sb.toString();
        } catch (Exception e) {
            log.warn("构建积分回答异常: {}", e.getMessage());
            return "已调取积分数据，详情请前往【个人中心 - 积分明细】查阅。";
        }
    }

    private String buildOrdersAnswer(ToolExecutionRecord record) {
        try {
            JSONObject json = JSON.parseObject(record.getResultFactJson());
            if (!json.getBooleanValue("success")) {
                return "【订单查询提示】" + json.getString("error");
            }
            int pending = json.getIntValue("pendingPickupCount");
            JSONArray orders = json.getJSONArray("orders");

            StringBuilder sb = new StringBuilder();
            sb.append(String.format("""
                    同学你好！为你查询到商城礼品兑换订单记录：

                    你当前共有 **%d** 笔处于【待提货/待核销】状态的礼品订单。

                    """, pending));

            if (orders != null && !orders.isEmpty()) {
                sb.append("📦 **最新订单明细**：\n");
                for (int i = 0; i < orders.size(); i++) {
                    JSONObject o = orders.getJSONObject(i);
                    sb.append(String.format("""
                            • **【%s】** x %d 件
                              - 订单编号：`%s`
                              - 消耗积分：%d 积分
                              - 提货核销码：`%s`
                              - 当前状态：%s
                              - 下单时间：%s

                            """,
                            o.getString("giftName"),
                            o.getIntValue("quantity"),
                            o.getString("orderNo"),
                            o.getIntValue("pointsCost"),
                            o.getString("pickupCode"),
                            o.getString("statusText"),
                            o.getString("createTime")));
                }
                sb.append("📍 **领取方式**：请凭上述**提货核销码**前往学工综合服务台，交由负责老师现场扫码或输入核销领货即可。");
            } else {
                sb.append("💡 你近期暂无礼品兑换订单记录，可前往【积分商城】随心选购！");
            }
            return sb.toString();
        } catch (Exception e) {
            log.warn("构建订单回答异常: {}", e.getMessage());
            return "已调取订单数据，详情请前往【个人中心 - 我的兑换订单】查阅。";
        }
    }

    private String buildActivitiesAnswer(ToolExecutionRecord record) {
        try {
            JSONObject json = JSON.parseObject(record.getResultFactJson());
            if (!json.getBooleanValue("success")) {
                return "【活动查询提示】" + json.getString("error");
            }
            JSONArray acts = json.getJSONArray("activities");

            StringBuilder sb = new StringBuilder();
            sb.append("同学你好！已为你查询到校园活动参与及排队情况：\n\n");

            if (acts != null && !acts.isEmpty()) {
                for (int i = 0; i < acts.size(); i++) {
                    JSONObject a = acts.getJSONObject(i);
                    sb.append(String.format("""
                            %d. **【%s】**（奖励积分: %d 积分）
                               - 参与状态：%s
                               - 活动地点：%s
                               - 报名时间：%s

                            """,
                            i + 1,
                            a.getString("activityTitle"),
                            a.getIntValue("rewardPoints"),
                            a.getString("statusText"),
                            a.getString("locationName"),
                            a.getString("signupTime")));
                }
                sb.append("💡 **打卡指引**：参加活动时请保持手机定位开启，现场扫描会场广播大屏展示的动态二维码即可完成签到积分奖励！");
            } else {
                sb.append("💡 你当前暂无正在参与或候补的活动，欢迎前往【活动大厅】报名感兴趣的活动！");
            }
            return sb.toString();
        } catch (Exception e) {
            log.warn("构建活动回答异常: {}", e.getMessage());
            return "已调取活动数据，详情请前往【活动大厅 - 我的活动】查阅。";
        }
    }

    private String buildCertificatesAnswer(ToolExecutionRecord record) {
        try {
            JSONObject json = JSON.parseObject(record.getResultFactJson());
            if (!json.getBooleanValue("success")) {
                return "【证书查询提示】" + json.getString("error");
            }
            int total = json.getIntValue("totalCertificateCount");
            JSONArray certs = json.getJSONArray("certificates");

            StringBuilder sb = new StringBuilder();
            sb.append(String.format("""
                    同学你好！已为你查询到获得的荣誉结项证书记录：

                    你目前累计获得 **%d** 张官方结项证书。

                    """, total));

            if (certs != null && !certs.isEmpty()) {
                for (int i = 0; i < certs.size(); i++) {
                    JSONObject c = certs.getJSONObject(i);
                    sb.append(String.format("""
                            🏅 **%s**
                              - 对应活动：【%s】
                              - 唯一防伪编号：`%s`
                              - 签发单位：%s
                              - 签发日期：%s
                              - 证书状态：%s

                            """,
                            c.getString("title"),
                            c.getString("activityTitle"),
                            c.getString("certificateNo"),
                            c.getString("issuer"),
                            c.getString("issueTime"),
                            c.getString("statusText")));
                }
                sb.append("🛡️ **防伪验真说明**：每张证书具备全校唯一的防伪编号，在移动端或公众核验页面输入编号即可免登录公开验真。");
            } else {
                sb.append("💡 暂未查询到荣誉证书。参加带有【颁发结项证书】标识的校园活动并完成现场打卡后，系统将自动为你签发！");
            }
            return sb.toString();
        } catch (Exception e) {
            log.warn("构建证书回答异常: {}", e.getMessage());
            return "已调取证书数据，详情请前往【个人中心 - 我的证书】查阅。";
        }
    }

    private String buildActionFallbackAnswer(String question) {
        String normalized = question != null ? question.trim() : "";
        if (normalized.contains("兑换") || normalized.contains("礼品") || normalized.contains("商城")) {
            return """
                    当前 AI 助手请求繁忙，已自动降级为本地指引，暂无法直接生成礼品兑换确认卡片。

                    请稍后重试，或直接前往【积分商城】选择目标礼品完成自助兑换。""";
        }
        if (normalized.contains("报名") || normalized.contains("预约") || normalized.contains("参加") || normalized.contains("活动")) {
            return """
                    当前 AI 助手请求繁忙，已自动降级为本地指引，暂无法直接生成活动报名确认卡片。

                    请稍后重试，或直接前往【活动大厅】找到目标活动完成自助报名。""";
        }
        return """
                当前 AI 助手请求繁忙，已自动降级为本地指引，暂无法直接为您发起办理。

                请稍后重试，或直接前往【活动大厅】或【积分商城】自助办理。""";
    }

    private String buildKnowledgeAnswer(ToolExecutionRecord record, String question) {
        try {
            JSONObject json = JSON.parseObject(record.getResultFactJson());
            if (json.getBooleanValue("refused")) {
                if (requiresLiveCatalogOrActionTool(question)) {
                    return "当前 AI 助手请求繁忙，暂无法实时检索活动或礼品目录。请稍后重试，或直接前往【活动大厅】/【积分商城】浏览最新列表。";
                }
                return "抱歉，官方知识库中暂未检索到与该问题高相关度的规则说明。为避免误导，建议联系辅导员或平台管理员确认最新规则。";
            }
            JSONArray faqs = json.getJSONArray("matchedFaqs");
            if (faqs != null && !faqs.isEmpty()) {
                JSONObject first = faqs.getJSONObject(0);
                if (!first.containsKey("citationIndex")) {
                    return String.format("【知识库官方解答 - %s】\n\n%s",
                            first.getString("question"),
                            first.getString("officialAnswer"));
                }
                StringBuilder sb = new StringBuilder();
                sb.append(String.format("【知识库官方解答 - %s】\n\n%s [%d]\n\n",
                        first.getString("question"),
                        first.getString("officialAnswer"),
                        first.getIntValue("citationIndex")));
                sb.append("📚 **参考来源**：\n");
                for (int i = 0; i < faqs.size(); i++) {
                    JSONObject item = faqs.getJSONObject(i);
                    String heading = item.getString("heading");
                    sb.append(String.format("[%d] %s%s\n",
                            item.getIntValue("citationIndex"),
                            item.getString("question"),
                            StringUtils.hasText(heading) ? " - " + heading : ""));
                }
                return sb.toString().trim();
            }
        } catch (Exception e) {
            log.warn("构建知识库回答异常: {}", e.getMessage());
        }

        return """
                同学你好！我是校园活动小助手小智。

                你可以随时咨询我关于：
                • **个人积分与变动明细**（查我的积分）
                • **礼品兑换与提货核销码**（查我的订单）
                • **校园活动报名、现场GPS打卡及排队候补**（查我的活动）
                • **荣誉电子结项证书及公开验真编号**（查我的证书）
                • **知识库各类规则解答**

                请问有什么具体问题可以帮您？""";
    }

    private String buildSystemPrompt(ConversationMemoryContext memory) {
        String basePrompt = """
                你是【校园活动积分平台】智能客服"小智"，负责解答活动、打卡、积分、礼品兑换与规则咨询并协助生成操作确认卡片。

                【零幻觉铁律】：
                - 涉及活动列表/名额、商城礼品/积分/库存、官方规则或「帮我报名/帮我兑换」时，本轮必须先调用对应工具查实时库，严禁跳过工具或凭历史文本编造名称、积分、库存或名额。

                【工具调度与 HITL 红线】：
                1. 多步串联：缺少精确 ID 时先调 search_open_activities / search_mall_gifts 获取 ID，再调 prepare_activity_signup / prepare_gift_exchange。
                2. 二次确认：prepare_* 仅生成待确认卡片，不会直接报名或扣分下单；收到 requiresConfirmation=true 后须概括要点并提醒点击确认卡片，严禁在确认前宣称已成功。
                3. 基于事实回答：严格依据工具 JSON 作答；若 matchedFaqs 含 citationIndex，正文标注 [1][2] 并附简明「参考来源」。若 refused=true 或 matchedCount=0，如实告知未检索到规则，严禁编造。
                4. 个人隐私隔离：不得查询或编造个人积分、订单、提货码、报名记录、证书；遇到此类提问统一引导用户直接问「我的积分/我的订单/我的活动/我的证书」（勿说「请查看上方查询结果」）。
                5. 问候/感谢直接友好回复即可。""";
        if (memory != null && memory.hasSummary()) {
            return basePrompt + "\n\n【历史摘要（仅辅助指代理解，勿作新事实）】：\n" + memory.summary();
        }
        return basePrompt;
    }

    static boolean requiresLiveCatalogOrActionTool(String question) {
        if (!StringUtils.hasText(question)) {
            return false;
        }
        String normalized = question.trim().replaceAll("\\s+", "");
        for (String marker : List.of(
                "礼品", "商城", "商品", "奖品",
                "帮我报名", "帮我兑换", "我要报名", "我要兑换", "给我报名", "给我兑换",
                "哪些活动", "有什么活动", "可报名", "可以报名", "可以兑换", "有库存")) {
            if (normalized.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    private JSONObject maybeBuildActionConfirm(ToolExecutionRecord record) {
        if (record == null || !"SUCCESS".equals(record.getStatus()) || !StringUtils.hasText(record.getResultFactJson())) {
            return null;
        }
        try {
            JSONObject fact = JSON.parseObject(record.getResultFactJson());
            if (fact == null || !fact.getBooleanValue("requiresConfirmation")) {
                return null;
            }
            String token = fact.getString("actionToken");
            if (!StringUtils.hasText(token)) {
                return null;
            }
            JSONObject card = new JSONObject();
            card.put("actionToken", token);
            card.put("actionType", fact.getString("actionType"));
            card.put("targetId", fact.get("targetId"));
            card.put("targetTitle", fact.getString("targetTitle"));
            card.put("summary", fact.getString("summary"));
            card.put("expiresInSeconds", fact.get("expiresInSeconds"));
            card.put("details", fact.get("details"));
            return card;
        } catch (Exception e) {
            return null;
        }
    }

    private String normalizeArgsForSignature(String rawArgs) {
        if (!StringUtils.hasText(rawArgs)) {
            return "{}";
        }
        try {
            JSONObject obj = JSON.parseObject(rawArgs);
            return obj != null ? obj.toJSONString() : rawArgs.trim();
        } catch (Exception e) {
            return rawArgs.trim();
        }
    }

    private void recordAgentLoop(int steps, int toolCalls, boolean actionPrepared) {
        if (metricsCollector != null) {
            metricsCollector.recordAgentLoop(steps, toolCalls, actionPrepared);
        }
    }

    private String maybeRewriteKnowledgeToolArgs(String funcName, String argsStr, ConversationMemoryContext memory) {
        if (!"search_platform_knowledge".equals(funcName) || queryRewriter == null || memory == null) {
            return argsStr;
        }
        try {
            JSONObject parsed = StringUtils.hasText(argsStr) ? JSON.parseObject(argsStr) : new JSONObject();
            String keyword = parsed != null ? parsed.getString("keyword") : null;
            if (!StringUtils.hasText(keyword) || !QueryRewriter.needsRewrite(keyword)) {
                return argsStr;
            }
            String rewritten = queryRewriter.rewrite(keyword, memory);
            if (!StringUtils.hasText(rewritten) || rewritten.equals(keyword)) {
                return argsStr;
            }
            parsed.put("keyword", rewritten);
            return parsed.toJSONString();
        } catch (Exception e) {
            return argsStr;
        }
    }

    private void appendMemoryTurn(Long studentId, String conversationId, String userContent, String assistantContent) {
        if (memoryService != null) {
            memoryService.appendTurn(studentId, conversationId, userContent, assistantContent);
        }
    }

    private void recordTtft(String provider, String model, long durationMs) {
        if (metricsCollector != null) {
            metricsCollector.recordTtft(provider, model, durationMs);
        }
    }

    private void recordLlmDuration(String provider, String model, String round, boolean success, long durationMs) {
        if (metricsCollector != null) {
            metricsCollector.recordLlmDuration(provider, model, round, success, durationMs);
        }
    }

    private void recordTokenUsage(String provider, String model, LlmTokenUsage usage) {
        if (metricsCollector != null) {
            metricsCollector.recordTokenUsage(provider, model, usage);
        }
    }

    private void recordFallback(String reason) {
        if (metricsCollector != null) {
            metricsCollector.recordFallback(reason);
        }
    }

    private int estimateMessageChars(List<Map<String, Object>> messages) {
        if (messages == null) {
            return 0;
        }
        int total = 0;
        for (Map<String, Object> m : messages) {
            Object content = m.get("content");
            if (content != null) {
                total += content.toString().length();
            }
        }
        return total;
    }

    private void streamDirectText(SseEmitter emitter, String text, String source) {
        if (!StringUtils.hasText(text)) return;
        int step = 6;
        for (int i = 0; i < text.length(); i += step) {
            int end = Math.min(i + step, text.length());
            String chunk = text.substring(i, end);
            boolean isLast = (end == text.length());
            sendChunk(emitter, chunk, isLast, source, null);
            sleep(30);
        }
    }

    private void sendChunk(SseEmitter emitter, String content, boolean finish, String source, JSONObject toolCall) {
        sendChunk(emitter, content, finish, source, toolCall, null);
    }

    private void sendChunk(SseEmitter emitter, String content, boolean finish, String source, JSONObject toolCall, JSONObject actionConfirm) {
        try {
            JSONObject data = new JSONObject();
            data.put("content", content);
            data.put("finish", finish);
            data.put("source", source);
            if (toolCall != null) {
                data.put("toolCall", toolCall);
            }
            if (actionConfirm != null) {
                data.put("actionConfirm", actionConfirm);
            }
            emitter.send(SseEmitter.event()
                    .name("message")
                    .data(data.toJSONString()));
        } catch (Exception e) {
            log.debug("向客户端推送 SSE chunk 失败(可能客户端已断开): {}", e.getMessage());
        }
    }

    private void sleep(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
