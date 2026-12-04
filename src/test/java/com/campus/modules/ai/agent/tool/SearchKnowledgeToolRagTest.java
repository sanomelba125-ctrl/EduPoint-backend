package com.campus.modules.ai.agent.tool;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.campus.modules.ai.rag.HybridRagService;
import com.campus.modules.ai.rag.model.RagChunkCandidate;
import com.campus.modules.ai.rag.model.RagSearchResult;
import com.campus.modules.ai.service.QaKnowledgeService;
import com.campus.modules.system.entity.QaKnowledge;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DisplayName("Day 2: SearchKnowledgeTool Hybrid RAG 引用溯源与拒答透传测试")
class SearchKnowledgeToolRagTest {

    private QaKnowledgeService qaKnowledgeService;
    private HybridRagService hybridRagService;
    private SearchKnowledgeTool tool;

    @BeforeEach
    void setUp() {
        qaKnowledgeService = mock(QaKnowledgeService.class);
        hybridRagService = mock(HybridRagService.class);
        tool = new SearchKnowledgeTool(qaKnowledgeService, hybridRagService);
    }

    @Test
    @DisplayName("Hybrid RAG 命中时返回 citationIndex [1][2] 与多路得分")
    void testRagHitsProduceCitations() {
        when(hybridRagService.isAvailable()).thenReturn(true);
        RagSearchResult ragResult = new RagSearchResult(
                "打卡提示超出范围",
                "打卡提示超出范围",
                List.of(
                        new RagChunkCandidate(101L, 2L, 0, "ACTIVITY", "为什么扫码打卡提示超出范围",
                                "GPS 定位核验", "请开启手机定位并处于300米范围内。", 0.89, 5.2, 0.032, 0.94),
                        new RagChunkCandidate(102L, 3L, 1, "ACTIVITY", "补签申诉流程",
                                "异常处理", "网络异常请联系现场工作人员补签。", 0.72, 3.1, 0.025, 0.65)
                ),
                false,
                0.94,
                false,
                "HYBRID_RRF_RERANK",
                42L
        );
        when(hybridRagService.retrieve(eq("打卡提示超出范围"), isNull(), isNull())).thenReturn(ragResult);

        String raw = tool.execute(101L, JSON.parseObject("{\"keyword\":\"打卡提示超出范围\"}"));
        JSONObject json = JSON.parseObject(raw);

        assertTrue(json.getBooleanValue("success"));
        assertFalse(json.getBooleanValue("refused"));
        assertEquals("HYBRID_RRF_RERANK", json.getString("retrievalStrategy"));
        assertEquals(2, json.getIntValue("matchedCount"));

        JSONArray citations = json.getJSONArray("citations");
        assertEquals(2, citations.size());
        assertEquals(1, citations.getJSONObject(0).getIntValue("index"));
        assertEquals("GPS 定位核验", citations.getJSONObject(0).getString("heading"));

        JSONArray faqs = json.getJSONArray("matchedFaqs");
        assertEquals(1, faqs.getJSONObject(0).getIntValue("citationIndex"));
        assertEquals(0.94, faqs.getJSONObject(0).getDoubleValue("rerankScore"), 1e-4);
        verify(qaKnowledgeService, never()).list(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class));
    }

    @Test
    @DisplayName("Hybrid RAG 低相关触发拒答时不回退旧版 SQL 模糊匹配")
    void testRagRefusalPropagatesWithoutSqlFallback() {
        when(hybridRagService.isAvailable()).thenReturn(true);
        when(hybridRagService.retrieve(anyString(), any(), isNull())).thenReturn(
                new RagSearchResult("今天食堂有什么菜", "今天食堂有什么菜", List.of(), true, 0.12, false, "HYBRID_RRF_RERANK", 15L)
        );

        String raw = tool.execute(101L, JSON.parseObject("{\"keyword\":\"今天食堂有什么菜\"}"));
        JSONObject json = JSON.parseObject(raw);

        assertTrue(json.getBooleanValue("success"));
        assertTrue(json.getBooleanValue("refused"));
        assertEquals(0, json.getIntValue("matchedCount"));
        assertTrue(json.getString("refusalHint").contains("严禁凭空编造"));
        verify(qaKnowledgeService, never()).list(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class));
    }

    @Test
    @DisplayName("分块表为空无候选时平滑回退旧版 QaKnowledgeService SQL 检索")
    void testEmptyRagIndexFallsBackToLegacyService() {
        when(hybridRagService.isAvailable()).thenReturn(true);
        when(hybridRagService.retrieve(anyString(), any(), isNull())).thenReturn(
                RagSearchResult.empty("积分", "积分", false, false, "NO_CANDIDATES", 5L)
        );

        QaKnowledge fallback = new QaKnowledge();
        fallback.setId(1L);
        fallback.setCategory("SCORE");
        fallback.setQuestion("如何获得积分？");
        fallback.setAnswer("现场扫码打卡即可获得积分。");
        when(qaKnowledgeService.list(any(com.baomidou.mybatisplus.core.conditions.Wrapper.class)))
                .thenReturn(List.of(fallback));

        String raw = tool.execute(101L, JSON.parseObject("{\"keyword\":\"积分\"}"));
        JSONObject json = JSON.parseObject(raw);

        assertTrue(json.getBooleanValue("success"));
        assertEquals("LEGACY_SQL_MATCH", json.getString("retrievalStrategy"));
        assertEquals(1, json.getIntValue("matchedCount"));
        assertEquals("如何获得积分？", json.getJSONArray("matchedFaqs").getJSONObject(0).getString("question"));
    }
}
