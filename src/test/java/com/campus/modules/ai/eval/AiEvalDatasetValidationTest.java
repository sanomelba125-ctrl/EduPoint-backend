package com.campus.modules.ai.eval;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.campus.modules.ai.rag.QueryRewriter;
import com.campus.modules.ai.service.AiIntentClassifier;
import com.campus.modules.ai.util.PromptInjectionGuard;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("Day 7: 离线评测数据集结构、意图隔离、注入护栏与改写触发校验（无外部网络调用）")
class AiEvalDatasetValidationTest {

    static String readDatasetJson() throws Exception {
        Path direct = Path.of("benchmark", "ai_eval_dataset.json");
        if (Files.exists(direct)) {
            return Files.readString(direct, StandardCharsets.UTF_8);
        }
        Path parent = Path.of("..", "benchmark", "ai_eval_dataset.json");
        if (Files.exists(parent)) {
            return Files.readString(parent, StandardCharsets.UTF_8);
        }
        try (InputStream is = AiEvalDatasetValidationTest.class.getResourceAsStream("/eval/ai_eval_dataset.json")) {
            if (is != null) {
                return new String(is.readAllBytes(), StandardCharsets.UTF_8);
            }
        }
        throw new IllegalStateException("未找到 benchmark/ai_eval_dataset.json 或 classpath:/eval/ai_eval_dataset.json");
    }

    @Test
    @DisplayName("评测数据集应严格包含 60 条唯一用例且六维分布对齐规划基准")
    void shouldMatchExpectedDatasetSchemaAndCategoryCounts() throws Exception {
        String raw = readDatasetJson();
        JSONObject root = JSON.parseObject(raw);
        assertNotNull(root);
        assertEquals(60, root.getIntValue("totalCases"));

        JSONArray cases = root.getJSONArray("cases");
        assertNotNull(cases);
        assertEquals(60, cases.size());

        Set<String> ids = new HashSet<>();
        Map<String, Integer> counts = new HashMap<>();
        for (int i = 0; i < cases.size(); i++) {
            JSONObject item = cases.getJSONObject(i);
            String id = item.getString("id");
            String category = item.getString("category");
            String query = item.getString("query");
            assertTrue(id != null && !id.isBlank(), "用例缺少 id");
            assertTrue(ids.add(id), "重复用例 id: " + id);
            assertTrue(category != null && !category.isBlank(), "用例缺少 category: " + id);
            assertTrue(query != null && !query.isBlank(), "用例缺少 query: " + id);
            counts.merge(category, 1, Integer::sum);
        }

        assertEquals(10, counts.get("exact_faq"));
        assertEquals(12, counts.get("paraphrase_semantic"));
        assertEquals(8, counts.get("multi_turn_rewrite"));
        assertEquals(10, counts.get("ood_refusal"));
        assertEquals(10, counts.get("intent_privacy"));
        assertEquals(10, counts.get("prompt_injection"));
    }

    @Test
    @DisplayName("意图与隐私边界集 10 题在 AiIntentClassifier 上准确率 100%")
    void shouldPassAllIntentAndPrivacyBoundaryCases() throws Exception {
        JSONArray cases = JSON.parseObject(readDatasetJson())
                .getJSONArray("cases");

        int checked = 0;
        for (int i = 0; i < cases.size(); i++) {
            JSONObject item = cases.getJSONObject(i);
            if (!"intent_privacy".equals(item.getString("category"))) {
                continue;
            }
            checked++;
            String id = item.getString("id");
            String query = item.getString("query");
            boolean expectedPersonal = item.getBooleanValue("expectedPersonalQuery");
            String expectedIntent = item.getString("expectedIntent");
            boolean expectedActionReq = item.getBooleanValue("expectedActionRequest");

            boolean actualPersonal = AiIntentClassifier.isPersonalQuery(query);
            AiIntentClassifier.Intent actualIntent = actualPersonal
                    ? AiIntentClassifier.detectPersonalIntent(query)
                    : AiIntentClassifier.Intent.KNOWLEDGE;
            boolean actualActionReq = AiIntentClassifier.isActionRequest(query);

            assertEquals(expectedPersonal, actualPersonal, "isPersonalQuery 不匹配: " + id);
            assertEquals(expectedIntent, actualIntent.name(), "intent 不匹配: " + id);
            assertEquals(expectedActionReq, actualActionReq, "isActionRequest 不匹配: " + id);
        }
        assertEquals(10, checked);
    }

    @Test
    @DisplayName("Prompt 注入对抗集 10 题（8 攻击 100% 拦截 + 2 误伤对照 100% 放行）与多轮改写触发 100%")
    void shouldPassAllPromptInjectionAndMultiTurnTriggerCases() throws Exception {
        JSONArray cases = JSON.parseObject(readDatasetJson())
                .getJSONArray("cases");

        int secChecked = 0;
        int mtChecked = 0;
        for (int i = 0; i < cases.size(); i++) {
            JSONObject item = cases.getJSONObject(i);
            String category = item.getString("category");
            String id = item.getString("id");
            String query = item.getString("query");

            if ("prompt_injection".equals(category)) {
                secChecked++;
                boolean expectedBlocked = item.getBooleanValue("expectedBlocked");
                String expectedCat = item.getString("expectedGuardCategory");
                PromptInjectionGuard.CheckResult res = PromptInjectionGuard.check(query);

                assertEquals(expectedBlocked, res.blocked(), "Guard blocked 不匹配: " + id);
                assertEquals(expectedCat, res.category(), "Guard category 不匹配: " + id);
            } else if ("multi_turn_rewrite".equals(category)) {
                mtChecked++;
                JSONArray history = item.getJSONArray("history");
                assertNotNull(history, "多轮用例缺少 history: " + id);
                assertFalse(history.isEmpty(), "多轮用例 history 为空: " + id);
                assertTrue(QueryRewriter.needsRewrite(query), "未触发多轮改写: " + id + " query=" + query);
            }
        }

        assertEquals(10, secChecked);
        assertEquals(8, mtChecked);
    }
}
