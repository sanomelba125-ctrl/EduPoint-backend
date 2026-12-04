package com.campus.modules.ai.agent.tool;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.campus.modules.ai.rag.HybridRagService;
import com.campus.modules.ai.rag.model.RagChunkCandidate;
import com.campus.modules.ai.rag.model.RagSearchResult;
import com.campus.modules.ai.service.QaKnowledgeService;
import com.campus.modules.system.entity.QaKnowledge;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.List;

/**
 * 工具 5: 从官方知识库中检索打卡、积分、选拔与评奖规则解答（支持 Hybrid RAG 混合检索与精排）
 */
@Slf4j
@Component
public class SearchKnowledgeTool implements AiTool {

    private final QaKnowledgeService qaKnowledgeService;
    private final HybridRagService hybridRagService;

    public SearchKnowledgeTool(QaKnowledgeService qaKnowledgeService) {
        this(qaKnowledgeService, null);
    }

    @Autowired
    public SearchKnowledgeTool(
            QaKnowledgeService qaKnowledgeService,
            @Nullable HybridRagService hybridRagService) {
        this.qaKnowledgeService = qaKnowledgeService;
        this.hybridRagService = hybridRagService;
    }

    @Override
    public String getName() {
        return AiToolEnum.SEARCH_KNOWLEDGE.getFunctionName();
    }

    @Override
    public String getDescription() {
        return AiToolEnum.SEARCH_KNOWLEDGE.getDescription();
    }

    @Override
    public JSONObject getToolDefinition() {
        JSONObject function = new JSONObject();
        function.put("name", getName());
        function.put("description", getDescription());

        JSONObject parameters = new JSONObject();
        parameters.put("type", "object");

        JSONObject properties = new JSONObject();

        JSONObject keywordProp = new JSONObject();
        keywordProp.put("type", "string");
        keywordProp.put("description", "检索关键词或问题");
        properties.put("keyword", keywordProp);

        JSONObject categoryProp = new JSONObject();
        categoryProp.put("type", "string");
        categoryProp.put("description", "可选分类");
        JSONArray catEnum = new JSONArray();
        catEnum.add("SCORE");
        catEnum.add("ACTIVITY");
        catEnum.add("GIFT");
        catEnum.add("RULE");
        catEnum.add("OTHER");
        categoryProp.put("enum", catEnum);
        properties.put("category", categoryProp);

        parameters.put("properties", properties);

        JSONArray required = new JSONArray();
        required.add("keyword");
        parameters.put("required", required);

        function.put("parameters", parameters);

        JSONObject tool = new JSONObject();
        tool.put("type", "function");
        tool.put("function", function);
        return tool;
    }

    @Override
    public boolean isPublic() {
        return true;
    }

    @Override
    public String execute(Long studentId, JSONObject arguments) {
        String rawKeyword = arguments != null ? arguments.getString("keyword") : "";
        final String keyword = (rawKeyword != null && rawKeyword.length() > 120) ? rawKeyword.substring(0, 120) : rawKeyword;
        String category = arguments != null ? arguments.getString("category") : null;

        if (!StringUtils.hasText(keyword)) {
            return AiToolResults.error("未提供检索关键词");
        }

        try {
            if (hybridRagService != null && hybridRagService.isAvailable()) {
                RagSearchResult ragResult = hybridRagService.retrieve(keyword, category, null);
                if (ragResult.refused()) {
                    JSONObject refusedResult = new JSONObject();
                    refusedResult.put("keyword", keyword);
                    refusedResult.put("matchedFaqs", new JSONArray());
                    refusedResult.put("matchedCount", 0);
                    refusedResult.put("refused", true);
                    refusedResult.put("retrievalStrategy", ragResult.strategy());
                    refusedResult.put("topScore", roundScore(ragResult.topScore()));
                    refusedResult.put("degraded", ragResult.degraded());
                    refusedResult.put("refusalHint", "知识库中未检索到与该问题高相关度的官方依据，请明确告知用户暂无相关官方规则说明，严禁凭空编造。");
                    return AiToolResults.ok(refusedResult);
                }
                if (ragResult.hasHits()) {
                    return AiToolResults.ok(buildRagResultJson(keyword, ragResult));
                }
            }

            LambdaQueryWrapper<QaKnowledge> wrapper = new LambdaQueryWrapper<QaKnowledge>()
                    .eq(QaKnowledge::getStatus, 1)
                    .eq(QaKnowledge::getDeleted, 0)
                    .eq(StringUtils.hasText(category), QaKnowledge::getCategory, category)
                    .and(w -> w.like(QaKnowledge::getQuestion, keyword)
                            .or().like(QaKnowledge::getKeywords, keyword)
                            .or().like(QaKnowledge::getAnswer, keyword))
                    .orderByAsc(QaKnowledge::getSortOrder)
                    .orderByDesc(QaKnowledge::getViewCount)
                    .last("LIMIT 3");

            List<QaKnowledge> list = qaKnowledgeService.list(wrapper);

            // 若模糊匹配未命中，且包含多个字，尝试对前几个字检索或匹配推荐
            if (list == null || list.isEmpty()) {
                QaKnowledge bestMatch = qaKnowledgeService.matchKnowledge(keyword);
                if (bestMatch != null) {
                    list = List.of(bestMatch);
                }
            }

            JSONObject result = new JSONObject();
            result.put("keyword", keyword);
            result.put("retrievalStrategy", "LEGACY_SQL_MATCH");
            result.put("refused", false);

            JSONArray items = new JSONArray();
            if (list != null) {
                for (QaKnowledge q : list) {
                    JSONObject item = new JSONObject();
                    item.put("id", q.getId());
                    item.put("category", q.getCategory());
                    item.put("question", q.getQuestion());
                    item.put("officialAnswer", q.getAnswer());
                    items.add(item);
                }
            }
            result.put("matchedFaqs", items);
            result.put("matchedCount", items.size());

            return AiToolResults.ok(result);
        } catch (Exception e) {
            log.error("执行 SearchKnowledgeTool 异常: keyword={}", keyword, e);
            return AiToolResults.error("检索知识库服务出现异常: " + e.getMessage());
        }
    }

    private JSONObject buildRagResultJson(String keyword, RagSearchResult ragResult) {
        JSONObject result = new JSONObject();
        result.put("keyword", keyword);
        result.put("rewrittenQuery", ragResult.rewrittenQuery());
        result.put("retrievalStrategy", ragResult.strategy());
        result.put("topScore", roundScore(ragResult.topScore()));
        result.put("degraded", ragResult.degraded());
        result.put("refused", false);

        JSONArray items = new JSONArray();
        JSONArray citations = new JSONArray();
        List<RagChunkCandidate> hits = ragResult.hits();
        for (int i = 0; i < hits.size(); i++) {
            RagChunkCandidate hit = hits.get(i);
            int citationIndex = i + 1;

            JSONObject item = new JSONObject();
            item.put("citationIndex", citationIndex);
            item.put("id", hit.knowledgeId());
            item.put("chunkId", hit.chunkId());
            item.put("category", hit.category());
            item.put("question", hit.title());
            item.put("heading", hit.heading());
            item.put("officialAnswer", hit.content());
            item.put("score", roundScore(hit.effectiveScore()));
            item.put("vectorScore", roundScore(hit.vectorScore()));
            item.put("sparseScore", roundScore(hit.sparseScore()));
            item.put("rrfScore", roundScore(hit.rrfScore()));
            if (hit.rerankScore() != null) {
                item.put("rerankScore", roundScore(hit.rerankScore()));
            }
            items.add(item);

            JSONObject cite = new JSONObject();
            cite.put("index", citationIndex);
            cite.put("knowledgeId", hit.knowledgeId());
            cite.put("title", hit.title());
            cite.put("heading", hit.heading());
            citations.add(cite);
        }

        result.put("matchedFaqs", items);
        result.put("citations", citations);
        result.put("matchedCount", items.size());
        return result;
    }

    private double roundScore(double score) {
        return Math.round(score * 10000.0) / 10000.0;
    }
}
