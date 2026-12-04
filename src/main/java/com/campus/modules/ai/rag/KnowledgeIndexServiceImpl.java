package com.campus.modules.ai.rag;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.campus.modules.ai.config.AiRagConfig;
import com.campus.modules.ai.entity.QaKnowledgeChunk;
import com.campus.modules.ai.rag.client.EmbeddingClient;
import com.campus.modules.ai.rag.model.RagSyncSummary;
import com.campus.modules.ai.rag.model.TextChunk;
import com.campus.modules.ai.rag.store.KnowledgeVectorStore;
import com.campus.modules.system.entity.QaKnowledge;
import com.campus.modules.system.mapper.QaKnowledgeMapper;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 知识库分块切片与向量索引同步实现（支持内容 Hash 增量跳过与启动自动预热）
 */
@Slf4j
@Service
public class KnowledgeIndexServiceImpl implements KnowledgeIndexService, DisposableBean {

    private final QaKnowledgeMapper qaKnowledgeMapper;
    private final DocumentChunker documentChunker;
    private final EmbeddingClient embeddingClient;
    private final KnowledgeVectorStore vectorStore;
    private final AiRagConfig aiRagConfig;

    private final ThreadPoolExecutor syncExecutor = new ThreadPoolExecutor(
            1,
            2,
            60L,
            TimeUnit.SECONDS,
            new LinkedBlockingQueue<>(64),
            new ThreadFactory() {
                private final AtomicInteger counter = new AtomicInteger(1);

                @Override
                public Thread newThread(Runnable r) {
                    Thread t = new Thread(r, "ai-rag-sync-" + counter.getAndIncrement());
                    t.setDaemon(true);
                    return t;
                }
            },
            new ThreadPoolExecutor.DiscardPolicy()
    );

    public KnowledgeIndexServiceImpl(
            QaKnowledgeMapper qaKnowledgeMapper,
            DocumentChunker documentChunker,
            EmbeddingClient embeddingClient,
            KnowledgeVectorStore vectorStore,
            AiRagConfig aiRagConfig) {
        this.qaKnowledgeMapper = qaKnowledgeMapper;
        this.documentChunker = documentChunker;
        this.embeddingClient = embeddingClient;
        this.vectorStore = vectorStore;
        this.aiRagConfig = aiRagConfig;
    }

    @Override
    @PreDestroy
    public void destroy() {
        syncExecutor.shutdown();
        try {
            if (!syncExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                syncExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            syncExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady() {
        if (aiRagConfig == null || !aiRagConfig.isEnabled() || !aiRagConfig.isAutoWarmupOnStartup()) {
            return;
        }
        syncExecutor.execute(() -> {
            try {
                long activeCount = vectorStore.countActiveChunks();
                if (activeCount == 0) {
                    RagSyncSummary summary = rebuildAllIndexes(false);
                    log.info("【AI RAG 索引预热】启动检测到索引为空，已完成构建: {}", summary);
                } else {
                    log.info("【AI RAG 索引预热】已存在 {} 个活跃知识分块", activeCount);
                }
            } catch (Exception e) {
                log.warn("【AI RAG 索引预热】启动异步检查异常（不影响主服务）: {}", e.getMessage());
            }
        });
    }

    @Override
    public int syncKnowledge(QaKnowledge knowledge) {
        SyncOutcome outcome = syncInternal(knowledge, false);
        return outcome.totalChunks();
    }

    @Override
    public void syncKnowledgeAsync(QaKnowledge knowledge) {
        if (knowledge == null || knowledge.getId() == null) {
            return;
        }
        if (syncExecutor.isShutdown()) {
            return;
        }
        syncExecutor.execute(() -> {
            try {
                syncKnowledge(knowledge);
            } catch (Exception e) {
                log.warn("【AI RAG 增量同步】异步同步知识条目失败: knowledgeId={}, err={}",
                        knowledge.getId(), e.getMessage());
            }
        });
    }

    @Override
    public void deleteKnowledgeIndex(Long knowledgeId) {
        if (knowledgeId == null) {
            return;
        }
        vectorStore.deleteByKnowledgeId(knowledgeId);
    }

    @Override
    public void updateKnowledgeStatus(Long knowledgeId, Integer status) {
        if (knowledgeId == null || status == null) {
            return;
        }
        vectorStore.updateStatusByKnowledgeId(knowledgeId, status);
    }

    @Override
    public RagSyncSummary rebuildAllIndexes(boolean forceReembed) {
        long startMs = System.currentTimeMillis();
        List<QaKnowledge> activeList = qaKnowledgeMapper.selectList(new LambdaQueryWrapper<QaKnowledge>()
                .eq(QaKnowledge::getDeleted, 0)
                .eq(QaKnowledge::getStatus, 1)
                .orderByAsc(QaKnowledge::getSortOrder)
                .orderByAsc(QaKnowledge::getId));

        if (activeList == null) {
            activeList = List.of();
        }

        Set<Long> activeIds = new HashSet<>();
        int indexedKnowledge = 0;
        int skippedKnowledge = 0;
        int totalChunks = 0;
        int embeddedChunks = 0;

        for (QaKnowledge item : activeList) {
            if (item == null || item.getId() == null) {
                continue;
            }
            activeIds.add(item.getId());
            SyncOutcome outcome = syncInternal(item, forceReembed);
            if (outcome.skipped()) {
                skippedKnowledge++;
            } else {
                indexedKnowledge++;
            }
            totalChunks += outcome.totalChunks();
            embeddedChunks += outcome.embeddedChunks();
        }

        vectorStore.deleteAllExceptKnowledgeIds(activeIds);
        long costMs = System.currentTimeMillis() - startMs;
        return new RagSyncSummary(
                activeList.size(),
                indexedKnowledge,
                totalChunks,
                embeddedChunks,
                skippedKnowledge,
                costMs
        );
    }

    @Override
    public long getActiveChunkCount() {
        return vectorStore.countActiveChunks();
    }

    private SyncOutcome syncInternal(QaKnowledge knowledge, boolean forceReembed) {
        if (knowledge == null || knowledge.getId() == null) {
            return new SyncOutcome(true, 0, 0);
        }
        if (!Integer.valueOf(1).equals(knowledge.getStatus()) || Integer.valueOf(1).equals(knowledge.getDeleted())) {
            vectorStore.deleteByKnowledgeId(knowledge.getId());
            return new SyncOutcome(false, 0, 0);
        }

        int chunkSize = aiRagConfig != null ? aiRagConfig.getChunkSize() : 400;
        int chunkOverlap = aiRagConfig != null ? aiRagConfig.getChunkOverlap() : 60;
        List<TextChunk> chunks = documentChunker.chunk(
                knowledge.getQuestion(),
                knowledge.getAnswer(),
                knowledge.getKeywords(),
                chunkSize,
                chunkOverlap
        );
        if (chunks.isEmpty()) {
            vectorStore.deleteByKnowledgeId(knowledge.getId());
            return new SyncOutcome(false, 0, 0);
        }

        boolean embedAvailable = embeddingClient != null && embeddingClient.isAvailable();
        String activeModel = embedAvailable ? embeddingClient.getModelName() : null;
        String safeCategory = StringUtils.hasText(knowledge.getCategory()) ? knowledge.getCategory().trim() : "RULE";
        String safeTitle = knowledge.getQuestion() != null ? knowledge.getQuestion().trim() : "";

        if (!forceReembed) {
            List<QaKnowledgeChunk> existing = vectorStore.findChunksByKnowledgeId(knowledge.getId());
            if (isIndexUpToDate(existing, chunks, safeCategory, safeTitle, embedAvailable, activeModel)) {
                return new SyncOutcome(true, existing.size(), 0);
            }
        }

        List<float[]> vectors = List.of();
        if (embedAvailable) {
            List<String> inputs = new ArrayList<>(chunks.size());
            for (TextChunk chunk : chunks) {
                inputs.add(documentChunker.buildEmbeddingInput(
                        safeTitle,
                        chunk.heading(),
                        knowledge.getKeywords(),
                        chunk.content()
                ));
            }
            vectors = embeddingClient.embedBatch(inputs);
        }

        List<QaKnowledgeChunk> entities = new ArrayList<>(chunks.size());
        int embeddedCount = 0;
        for (int i = 0; i < chunks.size(); i++) {
            TextChunk chunk = chunks.get(i);
            float[] vec = (vectors != null && i < vectors.size()) ? vectors.get(i) : null;
            String embJson = null;
            String embModel = null;
            Integer embDim = null;
            if (vec != null && vec.length > 0) {
                embJson = VectorMath.toJson(vec);
                embModel = activeModel;
                embDim = vec.length;
                embeddedCount++;
            }
            entities.add(QaKnowledgeChunk.builder()
                    .knowledgeId(knowledge.getId())
                    .chunkIndex(chunk.chunkIndex())
                    .category(safeCategory)
                    .title(safeTitle)
                    .heading(chunk.heading())
                    .content(chunk.content())
                    .contentHash(chunk.contentHash())
                    .embeddingModel(embModel)
                    .embeddingDim(embDim)
                    .embeddingJson(embJson)
                    .status(1)
                    .build());
        }

        vectorStore.replaceChunks(knowledge.getId(), entities);
        return new SyncOutcome(false, entities.size(), embeddedCount);
    }

    private boolean isIndexUpToDate(
            List<QaKnowledgeChunk> existing,
            List<TextChunk> expectedChunks,
            String expectedCategory,
            String expectedTitle,
            boolean embedAvailable,
            String activeModel) {
        if (existing == null || existing.size() != expectedChunks.size()) {
            return false;
        }
        for (int i = 0; i < expectedChunks.size(); i++) {
            QaKnowledgeChunk row = existing.get(i);
            TextChunk expected = expectedChunks.get(i);
            if (row == null) {
                return false;
            }
            if (!Integer.valueOf(1).equals(row.getStatus())) {
                return false;
            }
            if (!Objects.equals(expected.chunkIndex(), row.getChunkIndex())) {
                return false;
            }
            if (!Objects.equals(expected.contentHash(), row.getContentHash())) {
                return false;
            }
            if (!Objects.equals(expectedCategory, row.getCategory())
                    || !Objects.equals(expectedTitle, row.getTitle())) {
                return false;
            }
            if (embedAvailable) {
                if (!StringUtils.hasText(row.getEmbeddingJson()) || !Objects.equals(activeModel, row.getEmbeddingModel())) {
                    return false;
                }
            }
        }
        return true;
    }

    private record SyncOutcome(boolean skipped, int totalChunks, int embeddedChunks) {
    }
}
