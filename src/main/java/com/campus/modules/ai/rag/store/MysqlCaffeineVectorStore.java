package com.campus.modules.ai.rag.store;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.campus.modules.ai.config.AiRagConfig;
import com.campus.modules.ai.entity.QaKnowledgeChunk;
import com.campus.modules.ai.mapper.QaKnowledgeChunkMapper;
import com.campus.modules.ai.rag.VectorMath;
import com.campus.modules.ai.rag.model.RagChunkCandidate;
import com.campus.modules.ai.rag.model.SparseChunkHit;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 基于 MySQL ngram 全文索引 + Caffeine 堆内单位向量的轻量级混合检索存储实现
 */
@Slf4j
@Component
public class MysqlCaffeineVectorStore implements KnowledgeVectorStore {

    private static final String CACHE_KEY_ALL_ACTIVE = "ALL_ACTIVE";

    private final QaKnowledgeChunkMapper chunkMapper;
    private final Cache<String, List<CachedVectorChunk>> vectorCache;

    public MysqlCaffeineVectorStore(QaKnowledgeChunkMapper chunkMapper, AiRagConfig aiRagConfig) {
        this.chunkMapper = chunkMapper;
        int ttlMinutes = aiRagConfig != null ? Math.max(1, aiRagConfig.getVectorCacheTtlMinutes()) : 10;
        this.vectorCache = Caffeine.newBuilder()
                .maximumSize(1)
                .expireAfterWrite(ttlMinutes, TimeUnit.MINUTES)
                .build();
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public void replaceChunks(Long knowledgeId, List<QaKnowledgeChunk> chunks) {
        if (knowledgeId == null) {
            return;
        }
        chunkMapper.delete(new LambdaQueryWrapper<QaKnowledgeChunk>()
                .eq(QaKnowledgeChunk::getKnowledgeId, knowledgeId));
        if (chunks != null) {
            for (QaKnowledgeChunk chunk : chunks) {
                if (chunk != null) {
                    chunk.setId(null);
                    chunk.setKnowledgeId(knowledgeId);
                    chunkMapper.insert(chunk);
                }
            }
        }
        invalidateCache();
    }

    @Override
    public void deleteByKnowledgeId(Long knowledgeId) {
        if (knowledgeId == null) {
            return;
        }
        chunkMapper.delete(new LambdaQueryWrapper<QaKnowledgeChunk>()
                .eq(QaKnowledgeChunk::getKnowledgeId, knowledgeId));
        invalidateCache();
    }

    @Override
    public void deleteAllExceptKnowledgeIds(Collection<Long> activeKnowledgeIds) {
        if (activeKnowledgeIds == null || activeKnowledgeIds.isEmpty()) {
            chunkMapper.delete(new LambdaQueryWrapper<>());
        } else {
            chunkMapper.delete(new LambdaQueryWrapper<QaKnowledgeChunk>()
                    .notIn(QaKnowledgeChunk::getKnowledgeId, activeKnowledgeIds));
        }
        invalidateCache();
    }

    @Override
    public void updateStatusByKnowledgeId(Long knowledgeId, int status) {
        if (knowledgeId == null) {
            return;
        }
        chunkMapper.update(null, new LambdaUpdateWrapper<QaKnowledgeChunk>()
                .eq(QaKnowledgeChunk::getKnowledgeId, knowledgeId)
                .set(QaKnowledgeChunk::getStatus, status == 1 ? 1 : 0));
        invalidateCache();
    }

    @Override
    public List<QaKnowledgeChunk> findChunksByKnowledgeId(Long knowledgeId) {
        if (knowledgeId == null) {
            return List.of();
        }
        return chunkMapper.selectList(new LambdaQueryWrapper<QaKnowledgeChunk>()
                .eq(QaKnowledgeChunk::getKnowledgeId, knowledgeId)
                .orderByAsc(QaKnowledgeChunk::getChunkIndex));
    }

    @Override
    public List<RagChunkCandidate> searchVector(float[] normalizedQueryVector, String category, int topK) {
        if (normalizedQueryVector == null || normalizedQueryVector.length == 0 || topK <= 0) {
            return List.of();
        }
        List<CachedVectorChunk> activeChunks = getActiveChunks();
        if (activeChunks.isEmpty()) {
            return List.of();
        }

        String normalizedCategory = StringUtils.hasText(category) ? category.trim() : null;
        List<RagChunkCandidate> scored = new ArrayList<>();
        for (CachedVectorChunk chunk : activeChunks) {
            if (chunk.vector() == null || chunk.vector().length != normalizedQueryVector.length) {
                continue;
            }
            if (normalizedCategory != null && !normalizedCategory.equalsIgnoreCase(chunk.category())) {
                continue;
            }
            double score = VectorMath.dotProduct(normalizedQueryVector, chunk.vector());
            if (score > 0.0) {
                scored.add(new RagChunkCandidate(
                        chunk.id(),
                        chunk.knowledgeId(),
                        chunk.chunkIndex(),
                        chunk.category(),
                        chunk.title(),
                        chunk.heading(),
                        chunk.content(),
                        score,
                        0.0,
                        0.0,
                        null
                ));
            }
        }
        scored.sort(Comparator.comparingDouble(RagChunkCandidate::vectorScore).reversed());
        return scored.size() > topK ? new ArrayList<>(scored.subList(0, topK)) : scored;
    }

    @Override
    public List<RagChunkCandidate> searchSparse(String query, String category, int topK) {
        if (!StringUtils.hasText(query) || topK <= 0) {
            return List.of();
        }
        String sanitized = query.trim();
        if (sanitized.length() > 200) {
            sanitized = sanitized.substring(0, 200);
        }
        String normalizedCategory = StringUtils.hasText(category) ? category.trim() : null;

        try {
            List<SparseChunkHit> hits = chunkMapper.searchFullText(sanitized, normalizedCategory, topK);
            if (hits != null && !hits.isEmpty()) {
                List<RagChunkCandidate> candidates = new ArrayList<>(hits.size());
                for (SparseChunkHit hit : hits) {
                    if (hit == null || hit.getId() == null) {
                        continue;
                    }
                    candidates.add(new RagChunkCandidate(
                            hit.getId(),
                            hit.getKnowledgeId(),
                            hit.getChunkIndex() != null ? hit.getChunkIndex() : 0,
                            hit.getCategory(),
                            hit.getTitle(),
                            hit.getHeading(),
                            hit.getContent(),
                            0.0,
                            hit.getScore() != null ? hit.getScore() : 0.0,
                            0.0,
                            null
                    ));
                }
                return candidates;
            }
            return List.of();
        } catch (Exception e) {
            log.warn("MySQL ngram 全文检索异常，降级为内存词元匹配: {}", e.getMessage());
            return fallbackMemorySparseSearch(sanitized, normalizedCategory, topK);
        }
    }

    @Override
    public long countActiveChunks() {
        try {
            Long count = chunkMapper.selectCount(new LambdaQueryWrapper<QaKnowledgeChunk>()
                    .eq(QaKnowledgeChunk::getStatus, 1));
            return count != null ? count : 0L;
        } catch (Exception e) {
            log.debug("统计活跃知识分块数失败(可能表尚未初始化): {}", e.getMessage());
            return 0L;
        }
    }

    @Override
    public void invalidateCache() {
        vectorCache.invalidateAll();
    }

    private List<CachedVectorChunk> getActiveChunks() {
        List<CachedVectorChunk> cached = vectorCache.get(CACHE_KEY_ALL_ACTIVE, k -> loadActiveChunks());
        return cached != null ? cached : List.of();
    }

    private List<CachedVectorChunk> loadActiveChunks() {
        try {
            List<QaKnowledgeChunk> rows = chunkMapper.selectList(new LambdaQueryWrapper<QaKnowledgeChunk>()
                    .eq(QaKnowledgeChunk::getStatus, 1)
                    .orderByAsc(QaKnowledgeChunk::getKnowledgeId)
                    .orderByAsc(QaKnowledgeChunk::getChunkIndex));
            if (rows == null || rows.isEmpty()) {
                return List.of();
            }
            List<CachedVectorChunk> cached = new ArrayList<>(rows.size());
            for (QaKnowledgeChunk row : rows) {
                if (row == null || row.getId() == null) {
                    continue;
                }
                float[] parsed = VectorMath.fromJson(row.getEmbeddingJson());
                float[] normalized = parsed != null ? VectorMath.normalize(parsed) : null;
                cached.add(new CachedVectorChunk(
                        row.getId(),
                        row.getKnowledgeId(),
                        row.getChunkIndex() != null ? row.getChunkIndex() : 0,
                        row.getCategory(),
                        row.getTitle(),
                        row.getHeading(),
                        row.getContent(),
                        normalized
                ));
            }
            return List.copyOf(cached);
        } catch (Exception e) {
            log.warn("加载知识库活跃分块到 Caffeine 缓存失败: {}", e.getMessage());
            return List.of();
        }
    }

    private List<RagChunkCandidate> fallbackMemorySparseSearch(String query, String category, int topK) {
        List<CachedVectorChunk> chunks = getActiveChunks();
        if (chunks.isEmpty()) {
            return List.of();
        }
        Set<String> bigrams = extractBigrams(query);
        if (bigrams.isEmpty()) {
            return List.of();
        }
        List<RagChunkCandidate> scored = new ArrayList<>();
        for (CachedVectorChunk chunk : chunks) {
            if (category != null && !category.equalsIgnoreCase(chunk.category())) {
                continue;
            }
            String text = ((chunk.title() != null ? chunk.title() : "") + " "
                    + (chunk.content() != null ? chunk.content() : "")).toLowerCase(Locale.ROOT);
            int matches = 0;
            for (String gram : bigrams) {
                if (text.contains(gram)) {
                    matches++;
                }
            }
            if (matches > 0) {
                double score = (double) matches / bigrams.size();
                scored.add(new RagChunkCandidate(
                        chunk.id(),
                        chunk.knowledgeId(),
                        chunk.chunkIndex(),
                        chunk.category(),
                        chunk.title(),
                        chunk.heading(),
                        chunk.content(),
                        0.0,
                        score,
                        0.0,
                        null
                ));
            }
        }
        scored.sort(Comparator.comparingDouble(RagChunkCandidate::sparseScore).reversed());
        return scored.size() > topK ? new ArrayList<>(scored.subList(0, topK)) : scored;
    }

    private Set<String> extractBigrams(String query) {
        String clean = query.toLowerCase(Locale.ROOT).replaceAll("[\\s\\p{Punct}]+", "");
        Set<String> grams = new HashSet<>();
        if (clean.length() < 2) {
            if (!clean.isEmpty()) {
                grams.add(clean);
            }
            return grams;
        }
        for (int i = 0; i < clean.length() - 1; i++) {
            grams.add(clean.substring(i, i + 2));
        }
        return grams;
    }

    private record CachedVectorChunk(
            Long id,
            Long knowledgeId,
            int chunkIndex,
            String category,
            String title,
            String heading,
            String content,
            float[] vector
    ) {
    }
}
