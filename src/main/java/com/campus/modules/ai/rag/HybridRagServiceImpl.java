package com.campus.modules.ai.rag;

import com.campus.modules.ai.config.AiRagConfig;
import com.campus.modules.ai.metrics.AiMetricsCollector;
import com.campus.modules.ai.rag.client.EmbeddingClient;
import com.campus.modules.ai.rag.client.RerankClient;
import com.campus.modules.ai.rag.model.RagChunkCandidate;
import com.campus.modules.ai.rag.model.RagSearchResult;
import com.campus.modules.ai.rag.model.RerankHit;
import com.campus.modules.ai.rag.store.KnowledgeVectorStore;
import com.campus.modules.ai.service.ConversationMemoryContext;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Hybrid RAG 混合检索引擎实现：
 * Query Rewrite -> Dense Vector Recall + MySQL ngram Sparse Recall -> RRF Fusion -> Cross-Encoder Rerank + Refusal Gate
 */
@Slf4j
@Service
public class HybridRagServiceImpl implements HybridRagService {

    private static final double VECTOR_ONLY_REFUSAL_THRESHOLD = 0.30;

    private final AiRagConfig aiRagConfig;
    private final EmbeddingClient embeddingClient;
    private final RerankClient rerankClient;
    private final KnowledgeVectorStore vectorStore;
    private final QueryRewriter queryRewriter;
    private final AiMetricsCollector metricsCollector;

    @Autowired
    public HybridRagServiceImpl(
            AiRagConfig aiRagConfig,
            EmbeddingClient embeddingClient,
            RerankClient rerankClient,
            KnowledgeVectorStore vectorStore,
            @Nullable QueryRewriter queryRewriter,
            @Nullable AiMetricsCollector metricsCollector) {
        this.aiRagConfig = aiRagConfig;
        this.embeddingClient = embeddingClient;
        this.rerankClient = rerankClient;
        this.vectorStore = vectorStore;
        this.queryRewriter = queryRewriter;
        this.metricsCollector = metricsCollector;
    }

    @Override
    public boolean isAvailable() {
        return aiRagConfig != null && aiRagConfig.isEnabled();
    }

    @Override
    public RagSearchResult retrieve(String query, @Nullable String category, @Nullable ConversationMemoryContext memory) {
        long startMs = System.currentTimeMillis();
        if (!isAvailable() || !StringUtils.hasText(query)) {
            return RagSearchResult.empty(query, query, false, false, "DISABLED", System.currentTimeMillis() - startMs);
        }

        String trimmedQuery = query.trim();
        String effectiveQuery = (queryRewriter != null && memory != null)
                ? queryRewriter.rewrite(trimmedQuery, memory)
                : trimmedQuery;

        boolean degraded = false;
        List<RagChunkCandidate> vectorHits = List.of();
        if (embeddingClient != null && embeddingClient.isAvailable()) {
            float[] queryVec = embeddingClient.embed(effectiveQuery);
            if (queryVec != null && queryVec.length > 0) {
                vectorHits = vectorStore.searchVector(queryVec, category, aiRagConfig.getVectorTopK());
            } else {
                degraded = true;
            }
        } else {
            degraded = true;
        }

        List<RagChunkCandidate> sparseHits = vectorStore.searchSparse(effectiveQuery, category, aiRagConfig.getSparseTopK());

        if (vectorHits.isEmpty() && sparseHits.isEmpty()) {
            long latency = System.currentTimeMillis() - startMs;
            recordRetrieval("NO_CANDIDATES", false, false, degraded, latency);
            return RagSearchResult.empty(trimmedQuery, effectiveQuery, false, degraded, "NO_CANDIDATES", latency);
        }

        List<RagChunkCandidate> rrfCandidates = fuseRrf(
                vectorHits,
                sparseHits,
                Math.max(1, aiRagConfig.getRrfK()),
                Math.max(1, aiRagConfig.getRrfTopK())
        );

        int topN = aiRagConfig.getRerank() != null ? Math.max(1, aiRagConfig.getRerank().getTopN()) : 3;
        double minScore = aiRagConfig.getRerank() != null ? aiRagConfig.getRerank().getMinScore() : 0.35;

        if (rerankClient != null && rerankClient.isAvailable() && !rrfCandidates.isEmpty()) {
            List<String> docs = new ArrayList<>(rrfCandidates.size());
            for (RagChunkCandidate candidate : rrfCandidates) {
                docs.add(formatRerankDocument(candidate));
            }
            List<RerankHit> rerankHits = rerankClient.rerank(effectiveQuery, docs, topN);
            if (rerankHits != null && !rerankHits.isEmpty()) {
                List<RagChunkCandidate> reranked = new ArrayList<>(rerankHits.size());
                for (RerankHit hit : rerankHits) {
                    if (hit.index() >= 0 && hit.index() < rrfCandidates.size()) {
                        reranked.add(rrfCandidates.get(hit.index()).withRerankScore(hit.relevanceScore()));
                    }
                }
                reranked.sort(Comparator.comparingDouble(RagChunkCandidate::effectiveScore).reversed());
                if (!reranked.isEmpty()) {
                    double topScore = reranked.get(0).effectiveScore();
                    String strategy = resolveRerankStrategy(vectorHits, sparseHits);
                    long latency = System.currentTimeMillis() - startMs;

                    if (topScore < minScore) {
                        recordRetrieval(strategy, false, true, degraded, latency);
                        return new RagSearchResult(
                                trimmedQuery,
                                effectiveQuery,
                                List.of(),
                                true,
                                topScore,
                                degraded,
                                strategy,
                                latency
                        );
                    }

                    double keepThreshold = minScore * 0.5;
                    List<RagChunkCandidate> filtered = new ArrayList<>();
                    for (RagChunkCandidate c : reranked) {
                        if (c.effectiveScore() >= keepThreshold) {
                            filtered.add(c);
                        }
                    }
                    recordRetrieval(strategy, !filtered.isEmpty(), false, degraded, latency);
                    return new RagSearchResult(
                            trimmedQuery,
                            effectiveQuery,
                            filtered,
                            false,
                            topScore,
                            degraded,
                            strategy,
                            latency
                    );
                }
            }
            degraded = true;
        } else {
            degraded = true;
        }

        // Fallback when Rerank is unavailable or failed
        List<RagChunkCandidate> fallbackHits = rrfCandidates.size() > topN
                ? new ArrayList<>(rrfCandidates.subList(0, topN))
                : new ArrayList<>(rrfCandidates);

        String fallbackStrategy = resolveFallbackStrategy(vectorHits, sparseHits);
        long latency = System.currentTimeMillis() - startMs;

        if (!vectorHits.isEmpty() && sparseHits.isEmpty() && !fallbackHits.isEmpty()) {
            double topVecScore = fallbackHits.get(0).vectorScore();
            if (topVecScore < VECTOR_ONLY_REFUSAL_THRESHOLD) {
                recordRetrieval(fallbackStrategy, false, true, degraded, latency);
                return new RagSearchResult(
                        trimmedQuery,
                        effectiveQuery,
                        List.of(),
                        true,
                        topVecScore,
                        degraded,
                        fallbackStrategy,
                        latency
                );
            }
        }

        double topScore = fallbackHits.isEmpty() ? 0.0 : fallbackHits.get(0).effectiveScore();
        recordRetrieval(fallbackStrategy, !fallbackHits.isEmpty(), false, degraded, latency);
        return new RagSearchResult(
                trimmedQuery,
                effectiveQuery,
                fallbackHits,
                false,
                topScore,
                degraded,
                fallbackStrategy,
                latency
        );
    }

    /**
     * RRF 倒数排名融合：score = sum(1 / (rrfK + rank))
     */
    public static List<RagChunkCandidate> fuseRrf(
            List<RagChunkCandidate> vectorHits,
            List<RagChunkCandidate> sparseHits,
            int rrfK,
            int topK) {
        Map<Long, MutableCandidate> merged = new LinkedHashMap<>();

        if (vectorHits != null) {
            for (int i = 0; i < vectorHits.size(); i++) {
                RagChunkCandidate hit = vectorHits.get(i);
                if (hit == null || hit.chunkId() == null) {
                    continue;
                }
                double contribution = 1.0 / (rrfK + i + 1);
                MutableCandidate mc = merged.computeIfAbsent(hit.chunkId(), id -> new MutableCandidate(hit));
                mc.vectorScore = Math.max(mc.vectorScore, hit.vectorScore());
                mc.rrfScore += contribution;
            }
        }

        if (sparseHits != null) {
            for (int i = 0; i < sparseHits.size(); i++) {
                RagChunkCandidate hit = sparseHits.get(i);
                if (hit == null || hit.chunkId() == null) {
                    continue;
                }
                double contribution = 1.0 / (rrfK + i + 1);
                MutableCandidate mc = merged.computeIfAbsent(hit.chunkId(), id -> new MutableCandidate(hit));
                mc.sparseScore = Math.max(mc.sparseScore, hit.sparseScore());
                mc.rrfScore += contribution;
            }
        }

        List<RagChunkCandidate> result = new ArrayList<>(merged.size());
        for (MutableCandidate mc : merged.values()) {
            result.add(mc.toCandidate());
        }
        result.sort(Comparator.comparingDouble(RagChunkCandidate::rrfScore).reversed()
                .thenComparing(Comparator.comparingDouble(RagChunkCandidate::vectorScore).reversed())
                .thenComparing(Comparator.comparingDouble(RagChunkCandidate::sparseScore).reversed()));

        return result.size() > topK ? new ArrayList<>(result.subList(0, topK)) : result;
    }

    private String formatRerankDocument(RagChunkCandidate candidate) {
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

    private String resolveRerankStrategy(List<RagChunkCandidate> vectorHits, List<RagChunkCandidate> sparseHits) {
        if (vectorHits.isEmpty()) {
            return "SPARSE_RERANK";
        }
        if (sparseHits.isEmpty()) {
            return "VECTOR_RERANK";
        }
        return "HYBRID_RRF_RERANK";
    }

    private String resolveFallbackStrategy(List<RagChunkCandidate> vectorHits, List<RagChunkCandidate> sparseHits) {
        if (vectorHits.isEmpty()) {
            return "SPARSE_ONLY_FALLBACK";
        }
        if (sparseHits.isEmpty()) {
            return "VECTOR_ONLY_FALLBACK";
        }
        return "HYBRID_RRF_FALLBACK";
    }

    private void recordRetrieval(String strategy, boolean hit, boolean refused, boolean degraded, long latencyMs) {
        if (metricsCollector != null) {
            metricsCollector.recordRagRetrieval(strategy, hit, refused, degraded, latencyMs);
        }
    }

    private static final class MutableCandidate {
        private final RagChunkCandidate base;
        private double vectorScore;
        private double sparseScore;
        private double rrfScore;

        private MutableCandidate(RagChunkCandidate base) {
            this.base = base;
        }

        private RagChunkCandidate toCandidate() {
            return new RagChunkCandidate(
                    base.chunkId(),
                    base.knowledgeId(),
                    base.chunkIndex(),
                    base.category(),
                    base.title(),
                    base.heading(),
                    base.content(),
                    vectorScore,
                    sparseScore,
                    rrfScore,
                    null
            );
        }
    }
}
