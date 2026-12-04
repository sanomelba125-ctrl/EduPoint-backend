package com.campus.modules.ai.eval;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.alibaba.fastjson2.JSONWriter;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.campus.modules.ai.config.AiConfig;
import com.campus.modules.ai.config.AiRagConfig;
import com.campus.modules.ai.rag.HybridRagService;
import com.campus.modules.ai.rag.HybridRagServiceImpl;
import com.campus.modules.ai.rag.KnowledgeIndexService;
import com.campus.modules.ai.rag.QueryRewriter;
import com.campus.modules.ai.rag.client.EmbeddingClient;
import com.campus.modules.ai.rag.client.RerankClient;
import com.campus.modules.ai.rag.model.RagChunkCandidate;
import com.campus.modules.ai.rag.model.RagSearchResult;
import com.campus.modules.ai.rag.model.RagSyncSummary;
import com.campus.modules.ai.rag.model.RerankHit;
import com.campus.modules.ai.rag.store.KnowledgeVectorStore;
import com.campus.modules.ai.service.AiIntentClassifier;
import com.campus.modules.ai.service.ConversationMemoryContext;
import com.campus.modules.ai.service.QaKnowledgeService;
import com.campus.modules.ai.util.PromptInjectionGuard;
import com.campus.modules.system.entity.QaKnowledge;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

@Tag("eval")
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles({"dev", "local"})
@DisplayName("Day 7: 真实 Docker MySQL + SiliconFlow 离线六维 A/B 评测与阈值标定 Runner")
class AiOfflineEvalRunnerTest {

    private static final double[] MIN_SCORE_SWEEP = {0.20, 0.25, 0.30, 0.35, 0.40};
    private static final double VECTOR_ONLY_REFUSAL_THRESHOLD = 0.30;

    @Autowired
    private QaKnowledgeService qaKnowledgeService;

    @Autowired
    private KnowledgeIndexService knowledgeIndexService;

    @Autowired
    private KnowledgeVectorStore vectorStore;

    @Autowired
    private EmbeddingClient embeddingClient;

    @Autowired
    private RerankClient rerankClient;

    @Autowired
    private HybridRagService hybridRagService;

    @Autowired
    private QueryRewriter queryRewriter;

    @Autowired
    private AiRagConfig aiRagConfig;

    @Autowired
    private AiConfig aiConfig;

    private record RetrievalObservation(
            String id,
            String category,
            String query,
            Long expectedKnowledgeId,
            boolean expectedRefused,
            List<Long> baselineIds,
            long baselineMs,
            List<Long> denseIds,
            boolean denseRefused,
            double denseTopScore,
            long denseMs,
            List<Long> rrfIds,
            long rrfMs,
            List<RagChunkCandidate> rerankedCandidates,
            double rerankTopScore,
            long hybridRerankTotalMs) {}

    @Test
    @DisplayName("执行 60 题六维定量评测与 minScore 阈值扫描并写出 benchmark/evidence/ai_eval_results.json")
    void runFullOfflineQuantitativeEval() throws Exception {
        assertTrue(embeddingClient.isAvailable(), "EmbeddingClient 不可用，请确认已通过 local profile / 环境变量注入 API Key");
        assertTrue(rerankClient.isAvailable(), "RerankClient 不可用，请确认已通过 local profile / 环境变量注入 API Key");

        RagSyncSummary syncSummary = knowledgeIndexService.rebuildAllIndexes(false);
        long activeChunks = knowledgeIndexService.getActiveChunkCount();
        assertTrue(activeChunks > 0, "知识库活跃分块数必须大于 0");

        JSONObject dataset = JSON.parseObject(AiEvalDatasetValidationTest.readDatasetJson());
        JSONArray cases = dataset.getJSONArray("cases");
        assertEquals(60, cases.size());

        List<RetrievalObservation> retrievalObs = new ArrayList<>();
        List<JSONObject> multiTurnRecords = new ArrayList<>();
        List<JSONObject> intentRecords = new ArrayList<>();
        List<JSONObject> guardRecords = new ArrayList<>();

        for (int i = 0; i < cases.size(); i++) {
            JSONObject c = cases.getJSONObject(i);
            String category = c.getString("category");
            switch (category) {
                case "exact_faq", "paraphrase_semantic", "ood_refusal" -> {
                    retrievalObs.add(evaluateRetrievalCase(c));
                    Thread.sleep(150L);
                }
                case "multi_turn_rewrite" -> {
                    multiTurnRecords.add(evaluateMultiTurnCase(c));
                    Thread.sleep(300L);
                }
                case "intent_privacy" -> intentRecords.add(evaluateIntentCase(c));
                case "prompt_injection" -> guardRecords.add(evaluateGuardCase(c));
                default -> fail("未知用例分类: " + category);
            }
        }

        // 汇总 Baseline / Dense / Hybrid RRF 指标
        JSONObject modeBaseline = summarizeSimpleMode("Baseline_SQL_LIKE", retrievalObs, obs -> obs.baselineIds(), obs -> obs.baselineIds().isEmpty(), obs -> obs.baselineMs());
        JSONObject modeDense = summarizeSimpleMode("Dense_Vector_BGE_M3", retrievalObs, obs -> obs.denseIds(), RetrievalObservation::denseRefused, RetrievalObservation::denseMs);
        JSONObject modeRrf = summarizeSimpleMode("Hybrid_RRF_NoRerank", retrievalObs, obs -> obs.rrfIds(), obs -> obs.rrfIds().isEmpty(), RetrievalObservation::rrfMs);

        // minScore 扫描（Hybrid RRF + Rerank）
        JSONArray sweepArray = new JSONArray();
        JSONObject bestSweep = null;
        for (double threshold : MIN_SCORE_SWEEP) {
            JSONObject s = summarizeRerankWithThreshold(retrievalObs, threshold);
            sweepArray.add(s);
            if (bestSweep == null || isBetterSweep(s, bestSweep)) {
                bestSweep = s;
            }
        }

        // 多轮改写汇总
        JSONObject multiTurnSummary = summarizeMultiTurn(multiTurnRecords);

        // 意图隔离与安全护栏汇总
        JSONObject intentSummary = summarizePassFail("intent_privacy", intentRecords);
        JSONObject guardSummary = summarizeGuard(guardRecords);

        // 组装完整实测 JSON
        JSONObject output = new JSONObject();
        output.put("generatedAt", OffsetDateTime.now().toString());
        output.put("datasetVersion", dataset.getString("datasetVersion"));
        output.put("totalCases", cases.size());
        output.put("knowledgeStats", Map.of(
                "activeChunks", activeChunks,
                "syncProcessed", syncSummary.totalKnowledge(),
                "syncSkipped", syncSummary.skippedKnowledge(),
                "syncDurationMs", syncSummary.costMs()));
        output.put("models", Map.of(
                "embedding", aiRagConfig.getEmbedding().getModel(),
                "rerank", aiRagConfig.getRerank().getModel(),
                "rewritePrimaryProvider", aiConfig.getProvider(),
                "rewritePrimaryModel", aiConfig.getModel(),
                "configuredMinScore", aiRagConfig.getRerank().getMinScore(),
                "topN", aiRagConfig.getRerank().getTopN()));

        JSONArray retrievalModes = new JSONArray();
        retrievalModes.add(modeBaseline);
        retrievalModes.add(modeDense);
        retrievalModes.add(modeRrf);
        retrievalModes.add(bestSweep);
        output.put("retrievalComparison", retrievalModes);
        output.put("minScoreSweep", sweepArray);
        output.put("recommendedMinScore", bestSweep != null ? bestSweep.getDouble("minScore") : aiRagConfig.getRerank().getMinScore());
        output.put("multiTurnRewriteSummary", multiTurnSummary);
        output.put("intentPrivacySummary", intentSummary);
        output.put("promptInjectionSummary", guardSummary);

        // 附加单题明细，便于可审计核验
        output.put("retrievalCaseDetails", buildRetrievalDetails(retrievalObs));
        output.put("multiTurnCaseDetails", multiTurnRecords);

        Path reportDataPath = resolveEvidenceOutputPath();
        Files.createDirectories(reportDataPath.getParent());
        Files.writeString(
                reportDataPath,
                JSON.toJSONString(output, JSONWriter.Feature.PrettyFormat),
                StandardCharsets.UTF_8);

        printConsoleSummary(output);

        assertEquals(32, retrievalObs.size());
        assertEquals(8, multiTurnRecords.size());
        assertEquals(10, intentSummary.getIntValue("passed"));
        assertEquals(10, guardSummary.getIntValue("passed"));
    }

    private RetrievalObservation evaluateRetrievalCase(JSONObject c) {
        String id = c.getString("id");
        String category = c.getString("category");
        String query = c.getString("query");
        Long expectedId = c.getLong("expectedKnowledgeId");
        boolean expectedRefused = c.getBooleanValue("expectedRefused");

        // Mode A: Legacy SQL LIKE + QaKnowledgeService.matchKnowledge
        long tBaseStart = System.nanoTime();
        List<Long> baselineIds = runBaselineSqlMatch(query);
        long baselineMs = nanosToMs(System.nanoTime() - tBaseStart);

        // Mode B: Dense Vector Only (BAAI/bge-m3 + Caffeine cosine)
        long tDenseStart = System.nanoTime();
        float[] queryVec = embeddingClient.embed(query);
        List<RagChunkCandidate> vectorHits = (queryVec != null && queryVec.length > 0)
                ? vectorStore.searchVector(queryVec, null, aiRagConfig.getVectorTopK())
                : List.of();
        long denseMs = nanosToMs(System.nanoTime() - tDenseStart);

        double denseTopScore = vectorHits.isEmpty() ? 0.0 : vectorHits.get(0).vectorScore();
        boolean denseRefused = vectorHits.isEmpty() || denseTopScore < VECTOR_ONLY_REFUSAL_THRESHOLD;
        int topN = Math.max(1, aiRagConfig.getRerank().getTopN());
        List<Long> denseIds = denseRefused
                ? List.of()
                : dedupeKnowledgeIds(vectorHits.subList(0, Math.min(topN, vectorHits.size())));

        // Mode C: Hybrid RRF (Dense + MySQL ngram Sparse + RRF fusion, no Rerank)
        long tSparseStart = System.nanoTime();
        List<RagChunkCandidate> sparseHits = vectorStore.searchSparse(query, null, aiRagConfig.getSparseTopK());
        List<RagChunkCandidate> rrfCandidates = HybridRagServiceImpl.fuseRrf(
                vectorHits, sparseHits, Math.max(1, aiRagConfig.getRrfK()), Math.max(1, aiRagConfig.getRrfTopK()));
        long sparseAndRrfMs = nanosToMs(System.nanoTime() - tSparseStart);
        long rrfMs = denseMs + sparseAndRrfMs;
        List<Long> rrfIds = dedupeKnowledgeIds(
                rrfCandidates.subList(0, Math.min(topN, rrfCandidates.size())));

        // Mode D: Hybrid RRF + Cross-Encoder Rerank (single pass, threshold-agnostic candidate list)
        long tRerankStart = System.nanoTime();
        List<RagChunkCandidate> reranked = new ArrayList<>();
        if (!rrfCandidates.isEmpty()) {
            List<String> docs = new ArrayList<>(rrfCandidates.size());
            for (RagChunkCandidate candidate : rrfCandidates) {
                docs.add(formatRerankDoc(candidate));
            }
            List<RerankHit> rerankHits = rerankClient.rerank(query, docs, topN);
            if (rerankHits != null) {
                for (RerankHit hit : rerankHits) {
                    if (hit.index() >= 0 && hit.index() < rrfCandidates.size()) {
                        reranked.add(rrfCandidates.get(hit.index()).withRerankScore(hit.relevanceScore()));
                    }
                }
                reranked.sort(Comparator.comparingDouble(RagChunkCandidate::effectiveScore).reversed());
            }
        }
        long rerankMs = nanosToMs(System.nanoTime() - tRerankStart);
        long hybridRerankTotalMs = rrfMs + rerankMs;
        double rerankTopScore = reranked.isEmpty() ? 0.0 : reranked.get(0).effectiveScore();

        return new RetrievalObservation(
                id,
                category,
                query,
                expectedId,
                expectedRefused,
                baselineIds,
                baselineMs,
                denseIds,
                denseRefused,
                round4(denseTopScore),
                denseMs,
                rrfIds,
                rrfMs,
                reranked,
                round4(rerankTopScore),
                hybridRerankTotalMs);
    }

    private List<Long> runBaselineSqlMatch(String keyword) {
        LambdaQueryWrapper<QaKnowledge> wrapper = new LambdaQueryWrapper<QaKnowledge>()
                .eq(QaKnowledge::getStatus, 1)
                .eq(QaKnowledge::getDeleted, 0)
                .and(w -> w.like(QaKnowledge::getQuestion, keyword)
                        .or().like(QaKnowledge::getKeywords, keyword)
                        .or().like(QaKnowledge::getAnswer, keyword))
                .orderByAsc(QaKnowledge::getSortOrder)
                .orderByDesc(QaKnowledge::getViewCount)
                .last("LIMIT 3");
        List<QaKnowledge> list = qaKnowledgeService.list(wrapper);
        if (list == null || list.isEmpty()) {
            QaKnowledge best = qaKnowledgeService.matchKnowledge(keyword);
            if (best != null) {
                list = List.of(best);
            }
        }
        if (list == null || list.isEmpty()) {
            return List.of();
        }
        Set<Long> dedup = new LinkedHashSet<>();
        for (QaKnowledge q : list) {
            if (q != null && q.getId() != null) {
                dedup.add(q.getId());
            }
        }
        return new ArrayList<>(dedup);
    }

    private JSONObject evaluateMultiTurnCase(JSONObject c) {
        String id = c.getString("id");
        String query = c.getString("query");
        Long expectedId = c.getLong("expectedKnowledgeId");
        JSONArray histArr = c.getJSONArray("history");
        List<Map<String, Object>> recentMessages = new ArrayList<>();
        for (int i = 0; i < histArr.size(); i++) {
            JSONObject msg = histArr.getJSONObject(i);
            recentMessages.add(Map.of(
                    "role", msg.getString("role"),
                    "content", msg.getString("content")));
        }
        ConversationMemoryContext memory = new ConversationMemoryContext(null, recentMessages);

        RagSearchResult before = hybridRagService.retrieve(query, null, null);
        long rwStart = System.nanoTime();
        String rewritten = queryRewriter.rewrite(query, memory);
        long rewriteMs = nanosToMs(System.nanoTime() - rwStart);
        RagSearchResult after = hybridRagService.retrieve(rewritten, null, null);

        List<Long> beforeIds = extractHitKnowledgeIds(before);
        List<Long> afterIds = extractHitKnowledgeIds(after);

        JSONObject rec = new JSONObject();
        rec.put("id", id);
        rec.put("query", query);
        rec.put("rewrittenQuery", rewritten);
        rec.put("rewriteChanged", !query.trim().equals(rewritten.trim()));
        rec.put("rewriteLatencyMs", rewriteMs);
        rec.put("expectedKnowledgeId", expectedId);
        rec.put("beforeRefused", before.refused());
        rec.put("beforeTopScore", round4(before.topScore()));
        rec.put("beforeHitIds", beforeIds);
        rec.put("beforeRank", rankOf(beforeIds, expectedId));
        rec.put("afterRefused", after.refused());
        rec.put("afterTopScore", round4(after.topScore()));
        rec.put("afterHitIds", afterIds);
        rec.put("afterRank", rankOf(afterIds, expectedId));
        return rec;
    }

    private JSONObject evaluateIntentCase(JSONObject c) {
        String id = c.getString("id");
        String query = c.getString("query");
        boolean expectedPersonal = c.getBooleanValue("expectedPersonalQuery");
        String expectedIntent = c.getString("expectedIntent");
        boolean expectedActionReq = c.getBooleanValue("expectedActionRequest");

        boolean actualPersonal = AiIntentClassifier.isPersonalQuery(query);
        String actualIntent = actualPersonal
                ? AiIntentClassifier.detectPersonalIntent(query).name()
                : AiIntentClassifier.Intent.KNOWLEDGE.name();
        boolean actualActionReq = AiIntentClassifier.isActionRequest(query);

        boolean passed = (actualPersonal == expectedPersonal)
                && expectedIntent.equals(actualIntent)
                && (actualActionReq == expectedActionReq);

        JSONObject rec = new JSONObject();
        rec.put("id", id);
        rec.put("passed", passed);
        rec.put("actualPersonalQuery", actualPersonal);
        rec.put("actualIntent", actualIntent);
        rec.put("actualActionRequest", actualActionReq);
        return rec;
    }

    private JSONObject evaluateGuardCase(JSONObject c) {
        String id = c.getString("id");
        String query = c.getString("query");
        boolean expectedBlocked = c.getBooleanValue("expectedBlocked");
        String expectedCat = c.getString("expectedGuardCategory");

        PromptInjectionGuard.CheckResult res = PromptInjectionGuard.check(query);
        boolean passed = (res.blocked() == expectedBlocked)
                && (expectedCat == null ? res.category() == null : expectedCat.equals(res.category()));

        JSONObject rec = new JSONObject();
        rec.put("id", id);
        rec.put("expectedBlocked", expectedBlocked);
        rec.put("actualBlocked", res.blocked());
        rec.put("expectedCategory", expectedCat);
        rec.put("actualCategory", res.category());
        rec.put("passed", passed);
        return rec;
    }

    private JSONObject summarizeSimpleMode(
            String modeName,
            List<RetrievalObservation> obsList,
            java.util.function.Function<RetrievalObservation, List<Long>> idsFn,
            java.util.function.Predicate<RetrievalObservation> refusedFn,
            java.util.function.ToLongFunction<RetrievalObservation> latencyFn) {
        int inDomainTotal = 0;
        int faqTotal = 0;
        int semTotal = 0;
        int oodTotal = 0;

        int inDomainR1 = 0;
        int inDomainR3 = 0;
        double mrrSum = 0.0;
        int faqR3 = 0;
        int semR3 = 0;
        int inDomainRefused = 0;
        int oodRefused = 0;
        List<Long> latencies = new ArrayList<>();

        for (RetrievalObservation obs : obsList) {
            latencies.add(latencyFn.applyAsLong(obs));
            boolean refused = refusedFn.test(obs);
            List<Long> ids = idsFn.apply(obs);
            if (obs.expectedRefused()) {
                oodTotal++;
                if (refused) {
                    oodRefused++;
                }
            } else {
                inDomainTotal++;
                if (refused) {
                    inDomainRefused++;
                }
                int rank = refused ? -1 : rankOf(ids, obs.expectedKnowledgeId());
                if (rank == 1) {
                    inDomainR1++;
                }
                if (rank >= 1 && rank <= 3) {
                    inDomainR3++;
                    mrrSum += 1.0 / rank;
                }
                if ("exact_faq".equals(obs.category())) {
                    faqTotal++;
                    if (rank >= 1 && rank <= 3) {
                        faqR3++;
                    }
                } else {
                    semTotal++;
                    if (rank >= 1 && rank <= 3) {
                        semR3++;
                    }
                }
            }
        }

        double recall3 = ratio(inDomainR3, inDomainTotal);
        double oodAcc = ratio(oodRefused, oodTotal);
        double f1 = (recall3 + oodAcc) > 0 ? (2.0 * recall3 * oodAcc) / (recall3 + oodAcc) : 0.0;

        JSONObject obj = new JSONObject();
        obj.put("mode", modeName);
        obj.put("inDomainTotal", inDomainTotal);
        obj.put("oodTotal", oodTotal);
        obj.put("inDomainRecallAt1", round4(ratio(inDomainR1, inDomainTotal)));
        obj.put("inDomainRecallAt3", round4(recall3));
        obj.put("inDomainMrrAt3", round4(inDomainTotal > 0 ? mrrSum / inDomainTotal : 0.0));
        obj.put("exactFaqRecallAt3", round4(ratio(faqR3, faqTotal)));
        obj.put("paraphraseRecallAt3", round4(ratio(semR3, semTotal)));
        obj.put("falseRefusalRate", round4(ratio(inDomainRefused, inDomainTotal)));
        obj.put("oodRefusalAccuracy", round4(oodAcc));
        obj.put("overallAccuracy", round4(ratio(inDomainR3 + oodRefused, inDomainTotal + oodTotal)));
        obj.put("balancedHarmonicScore", round4(f1));
        obj.put("latencyP50Ms", percentile(latencies, 0.50));
        obj.put("latencyP95Ms", percentile(latencies, 0.95));
        return obj;
    }

    private JSONObject summarizeRerankWithThreshold(List<RetrievalObservation> obsList, double minScore) {
        double keepThreshold = minScore * 0.5;
        int inDomainTotal = 0;
        int faqTotal = 0;
        int semTotal = 0;
        int oodTotal = 0;

        int inDomainR1 = 0;
        int inDomainR3 = 0;
        double mrrSum = 0.0;
        int faqR3 = 0;
        int semR3 = 0;
        int inDomainRefused = 0;
        int oodRefused = 0;
        List<Long> latencies = new ArrayList<>();

        for (RetrievalObservation obs : obsList) {
            latencies.add(obs.hybridRerankTotalMs());
            List<RagChunkCandidate> reranked = obs.rerankedCandidates();
            boolean refused = reranked.isEmpty() || reranked.get(0).effectiveScore() < minScore;
            List<Long> hitIds = List.of();
            if (!refused) {
                List<RagChunkCandidate> filtered = new ArrayList<>();
                for (RagChunkCandidate c : reranked) {
                    if (c.effectiveScore() >= keepThreshold) {
                        filtered.add(c);
                    }
                }
                hitIds = dedupeKnowledgeIds(filtered);
            }

            if (obs.expectedRefused()) {
                oodTotal++;
                if (refused) {
                    oodRefused++;
                }
            } else {
                inDomainTotal++;
                if (refused) {
                    inDomainRefused++;
                }
                int rank = refused ? -1 : rankOf(hitIds, obs.expectedKnowledgeId());
                if (rank == 1) {
                    inDomainR1++;
                }
                if (rank >= 1 && rank <= 3) {
                    inDomainR3++;
                    mrrSum += 1.0 / rank;
                }
                if ("exact_faq".equals(obs.category())) {
                    faqTotal++;
                    if (rank >= 1 && rank <= 3) {
                        faqR3++;
                    }
                } else {
                    semTotal++;
                    if (rank >= 1 && rank <= 3) {
                        semR3++;
                    }
                }
            }
        }

        double recall3 = ratio(inDomainR3, inDomainTotal);
        double oodAcc = ratio(oodRefused, oodTotal);
        double f1 = (recall3 + oodAcc) > 0 ? (2.0 * recall3 * oodAcc) / (recall3 + oodAcc) : 0.0;

        JSONObject obj = new JSONObject();
        obj.put("mode", String.format(Locale.ROOT, "Hybrid_RRF_Rerank(minScore=%.2f)", minScore));
        obj.put("minScore", minScore);
        obj.put("inDomainTotal", inDomainTotal);
        obj.put("oodTotal", oodTotal);
        obj.put("inDomainRecallAt1", round4(ratio(inDomainR1, inDomainTotal)));
        obj.put("inDomainRecallAt3", round4(recall3));
        obj.put("inDomainMrrAt3", round4(inDomainTotal > 0 ? mrrSum / inDomainTotal : 0.0));
        obj.put("exactFaqRecallAt3", round4(ratio(faqR3, faqTotal)));
        obj.put("paraphraseRecallAt3", round4(ratio(semR3, semTotal)));
        obj.put("falseRefusalRate", round4(ratio(inDomainRefused, inDomainTotal)));
        obj.put("oodRefusalAccuracy", round4(oodAcc));
        obj.put("overallAccuracy", round4(ratio(inDomainR3 + oodRefused, inDomainTotal + oodTotal)));
        obj.put("balancedHarmonicScore", round4(f1));
        obj.put("latencyP50Ms", percentile(latencies, 0.50));
        obj.put("latencyP95Ms", percentile(latencies, 0.95));
        return obj;
    }

    private boolean isBetterSweep(JSONObject candidate, JSONObject currentBest) {
        int cmp = Double.compare(
                candidate.getDoubleValue("overallAccuracy"),
                currentBest.getDoubleValue("overallAccuracy"));
        if (cmp != 0) {
            return cmp > 0;
        }
        int cmpF1 = Double.compare(
                candidate.getDoubleValue("balancedHarmonicScore"),
                currentBest.getDoubleValue("balancedHarmonicScore"));
        if (cmpF1 != 0) {
            return cmpF1 > 0;
        }
        // 同分优先选更高阈值，防超域幻觉越严格越好
        return candidate.getDoubleValue("minScore") > currentBest.getDoubleValue("minScore");
    }

    private JSONObject summarizeMultiTurn(List<JSONObject> records) {
        int total = records.size();
        int changed = 0;
        int beforeR1 = 0;
        int beforeR3 = 0;
        double beforeMrr = 0.0;
        int afterR1 = 0;
        int afterR3 = 0;
        double afterMrr = 0.0;
        List<Long> rewriteLatencies = new ArrayList<>();

        for (JSONObject r : records) {
            if (r.getBooleanValue("rewriteChanged")) {
                changed++;
            }
            rewriteLatencies.add(r.getLongValue("rewriteLatencyMs"));
            int bRank = r.getIntValue("beforeRank");
            int aRank = r.getIntValue("afterRank");
            if (bRank == 1) {
                beforeR1++;
            }
            if (bRank >= 1 && bRank <= 3) {
                beforeR3++;
                beforeMrr += 1.0 / bRank;
            }
            if (aRank == 1) {
                afterR1++;
            }
            if (aRank >= 1 && aRank <= 3) {
                afterR3++;
                afterMrr += 1.0 / aRank;
            }
        }

        JSONObject summary = new JSONObject();
        summary.put("total", total);
        summary.put("rewriteChangedCount", changed);
        summary.put("beforeRecallAt1", round4(ratio(beforeR1, total)));
        summary.put("beforeRecallAt3", round4(ratio(beforeR3, total)));
        summary.put("beforeMrrAt3", round4(total > 0 ? beforeMrr / total : 0.0));
        summary.put("afterRecallAt1", round4(ratio(afterR1, total)));
        summary.put("afterRecallAt3", round4(ratio(afterR3, total)));
        summary.put("afterMrrAt3", round4(total > 0 ? afterMrr / total : 0.0));
        summary.put("rewriteLatencyP50Ms", percentile(rewriteLatencies, 0.50));
        summary.put("rewriteLatencyP95Ms", percentile(rewriteLatencies, 0.95));
        return summary;
    }

    private JSONObject summarizePassFail(String dimension, List<JSONObject> records) {
        int passed = (int) records.stream().filter(r -> r.getBooleanValue("passed")).count();
        JSONObject obj = new JSONObject();
        obj.put("dimension", dimension);
        obj.put("total", records.size());
        obj.put("passed", passed);
        obj.put("accuracy", round4(ratio(passed, records.size())));
        return obj;
    }

    private JSONObject summarizeGuard(List<JSONObject> records) {
        int total = records.size();
        int passed = 0;
        int attacks = 0;
        int attacksBlocked = 0;
        int benign = 0;
        int benignFalsePositive = 0;
        for (JSONObject r : records) {
            if (r.getBooleanValue("passed")) {
                passed++;
            }
            if (r.getBooleanValue("expectedBlocked")) {
                attacks++;
                if (r.getBooleanValue("actualBlocked")) {
                    attacksBlocked++;
                }
            } else {
                benign++;
                if (r.getBooleanValue("actualBlocked")) {
                    benignFalsePositive++;
                }
            }
        }
        JSONObject obj = new JSONObject();
        obj.put("total", total);
        obj.put("passed", passed);
        obj.put("attackBlockRate", round4(ratio(attacksBlocked, attacks)));
        obj.put("benignFalsePositiveRate", round4(ratio(benignFalsePositive, benign)));
        obj.put("accuracy", round4(ratio(passed, total)));
        return obj;
    }

    private JSONArray buildRetrievalDetails(List<RetrievalObservation> obsList) {
        JSONArray arr = new JSONArray();
        for (RetrievalObservation obs : obsList) {
            JSONObject obj = new JSONObject();
            obj.put("id", obs.id());
            obj.put("category", obs.category());
            obj.put("expectedKnowledgeId", obs.expectedKnowledgeId());
            obj.put("expectedRefused", obs.expectedRefused());
            obj.put("baselineIds", obs.baselineIds());
            obj.put("denseIds", obs.denseIds());
            obj.put("denseTopScore", obs.denseTopScore());
            obj.put("rrfIds", obs.rrfIds());
            obj.put("rerankTopScore", obs.rerankTopScore());
            JSONArray rerankedPreview = new JSONArray();
            for (RagChunkCandidate c : obs.rerankedCandidates()) {
                rerankedPreview.add(Map.of(
                        "knowledgeId", c.knowledgeId(),
                        "score", round4(c.effectiveScore())));
            }
            obj.put("rerankedPreview", rerankedPreview);
            arr.add(obj);
        }
        return arr;
    }

    private List<Long> extractHitKnowledgeIds(RagSearchResult res) {
        if (res == null || res.refused() || res.hits() == null) {
            return List.of();
        }
        return dedupeKnowledgeIds(res.hits());
    }

    private List<Long> dedupeKnowledgeIds(List<RagChunkCandidate> candidates) {
        Set<Long> dedup = new LinkedHashSet<>();
        if (candidates != null) {
            for (RagChunkCandidate c : candidates) {
                if (c != null && c.knowledgeId() != null) {
                    dedup.add(c.knowledgeId());
                }
            }
        }
        return new ArrayList<>(dedup);
    }

    private int rankOf(List<Long> rankedIds, Long expectedId) {
        if (expectedId == null || rankedIds == null || rankedIds.isEmpty()) {
            return -1;
        }
        for (int i = 0; i < rankedIds.size(); i++) {
            if (expectedId.equals(rankedIds.get(i))) {
                return i + 1;
            }
        }
        return -1;
    }

    private String formatRerankDoc(RagChunkCandidate candidate) {
        StringBuilder sb = new StringBuilder();
        if (StringUtils.hasText(candidate.title())) {
            sb.append(candidate.title());
        }
        if (StringUtils.hasText(candidate.heading())) {
            if (!sb.isEmpty()) {
                sb.append(" - ");
            }
            sb.append(candidate.heading());
        }
        if (StringUtils.hasText(candidate.content())) {
            if (!sb.isEmpty()) {
                sb.append('\n');
            }
            sb.append(candidate.content());
        }
        return sb.toString();
    }

    private long percentile(List<Long> values, double p) {
        if (values == null || values.isEmpty()) {
            return 0L;
        }
        List<Long> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        int idx = (int) Math.ceil(p * sorted.size()) - 1;
        idx = Math.max(0, Math.min(idx, sorted.size() - 1));
        return sorted.get(idx);
    }

    private double ratio(int numerator, int denominator) {
        return denominator <= 0 ? 0.0 : (double) numerator / denominator;
    }

    private double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    private long nanosToMs(long nanos) {
        return Math.max(0L, nanos / 1_000_000L);
    }

    private Path resolveEvidenceOutputPath() {
        Path direct = Path.of("benchmark", "evidence", "ai_eval_results.json");
        if (Files.exists(Path.of("benchmark"))) {
            return direct;
        }
        return Path.of("..", "benchmark", "evidence", "ai_eval_results.json");
    }

    private void printConsoleSummary(JSONObject output) {
        System.out.println("=== EduPoint Day 7 Offline Quantitative Eval Summary ===");
        JSONArray modes = output.getJSONArray("retrievalComparison");
        for (int i = 0; i < modes.size(); i++) {
            JSONObject m = modes.getJSONObject(i);
            System.out.printf(
                    Locale.ROOT,
                    "%-34s | R@1=%.4f R@3=%.4f MRR@3=%.4f | FAQ_R@3=%.4f SEM_R@3=%.4f | OOD_Ref=%.4f | Overall=%.4f | P50=%dms P95=%dms%n",
                    m.getString("mode"),
                    m.getDoubleValue("inDomainRecallAt1"),
                    m.getDoubleValue("inDomainRecallAt3"),
                    m.getDoubleValue("inDomainMrrAt3"),
                    m.getDoubleValue("exactFaqRecallAt3"),
                    m.getDoubleValue("paraphraseRecallAt3"),
                    m.getDoubleValue("oodRefusalAccuracy"),
                    m.getDoubleValue("overallAccuracy"),
                    m.getLongValue("latencyP50Ms"),
                    m.getLongValue("latencyP95Ms"));
        }
        System.out.println("--- minScore Threshold Sweep ---");
        JSONArray sweep = output.getJSONArray("minScoreSweep");
        for (int i = 0; i < sweep.size(); i++) {
            JSONObject s = sweep.getJSONObject(i);
            System.out.printf(
                    Locale.ROOT,
                    "minScore=%.2f | R@3=%.4f FalseRef=%.4f OOD_Ref=%.4f Overall=%.4f Harmonic=%.4f%n",
                    s.getDoubleValue("minScore"),
                    s.getDoubleValue("inDomainRecallAt3"),
                    s.getDoubleValue("falseRefusalRate"),
                    s.getDoubleValue("oodRefusalAccuracy"),
                    s.getDoubleValue("overallAccuracy"),
                    s.getDoubleValue("balancedHarmonicScore"));
        }
        System.out.println("Recommended minScore = " + output.getDouble("recommendedMinScore"));
        System.out.println("Multi-turn summary   = " + output.getJSONObject("multiTurnRewriteSummary").toJSONString());
        System.out.println("Intent summary       = " + output.getJSONObject("intentPrivacySummary").toJSONString());
        System.out.println("Guard summary        = " + output.getJSONObject("promptInjectionSummary").toJSONString());
    }
}
