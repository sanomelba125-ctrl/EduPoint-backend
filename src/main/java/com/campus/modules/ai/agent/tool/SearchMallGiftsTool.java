package com.campus.modules.ai.agent.tool;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.campus.modules.mall.entity.Gift;
import com.campus.modules.mall.mapper.GiftMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.util.List;

/**
 * 公开工具：按关键词或积分预算检索积分商城在架礼品列表
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SearchMallGiftsTool implements AiTool {

    private final GiftMapper giftMapper;

    @Override
    public String getName() {
        return AiToolEnum.SEARCH_MALL_GIFTS.getFunctionName();
    }

    @Override
    public String getDescription() {
        return AiToolEnum.SEARCH_MALL_GIFTS.getDescription();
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
        keywordProp.put("description", "礼品关键词");
        properties.put("keyword", keywordProp);

        JSONObject maxPointsProp = new JSONObject();
        maxPointsProp.put("type", "integer");
        maxPointsProp.put("description", "积分上限");
        properties.put("maxPoints", maxPointsProp);

        JSONObject onlyInStockProp = new JSONObject();
        onlyInStockProp.put("type", "boolean");
        onlyInStockProp.put("description", "仅看有库存(默认true)");
        onlyInStockProp.put("default", true);
        properties.put("onlyInStock", onlyInStockProp);

        JSONObject limitProp = new JSONObject();
        limitProp.put("type", "integer");
        limitProp.put("description", "条数(默认5,最大10)");
        limitProp.put("default", 5);
        properties.put("limit", limitProp);

        parameters.put("properties", properties);
        parameters.put("required", new JSONArray());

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
        try {
            String keyword = arguments != null ? arguments.getString("keyword") : null;
            if (keyword != null) {
                keyword = keyword.trim();
                if (keyword.length() > 60) {
                    keyword = keyword.substring(0, 60);
                }
            }
            Integer maxPoints = arguments != null ? arguments.getInteger("maxPoints") : null;
            boolean onlyInStock = arguments == null
                    || !arguments.containsKey("onlyInStock")
                    || Boolean.TRUE.equals(arguments.getBoolean("onlyInStock"));
            int limit = 5;
            if (arguments != null && arguments.getInteger("limit") != null) {
                int rawLimit = arguments.getInteger("limit");
                if (rawLimit > 0) {
                    limit = Math.min(rawLimit, 10);
                }
            }

            final String kw = keyword;
            LambdaQueryWrapper<Gift> wrapper = new LambdaQueryWrapper<Gift>()
                    .eq(Gift::getDeleted, 0)
                    .eq(Gift::getStatus, 1)
                    .gt(onlyInStock, Gift::getStock, 0)
                    .le(maxPoints != null && maxPoints > 0, Gift::getPointsRequired, maxPoints)
                    .and(StringUtils.hasText(kw), w -> w.like(Gift::getName, kw)
                            .or().like(Gift::getDescription, kw))
                    .orderByAsc(Gift::getPointsRequired)
                    .orderByDesc(Gift::getStock)
                    .last("LIMIT " + limit);

            List<Gift> gifts = giftMapper.selectList(wrapper);
            JSONArray items = new JSONArray();
            if (gifts != null) {
                for (Gift g : gifts) {
                    int stock = g.getStock() != null ? g.getStock() : 0;
                    JSONObject item = new JSONObject();
                    item.put("giftId", g.getId());
                    item.put("name", text(g.getName()));
                    item.put("description", text(g.getDescription()));
                    item.put("pointsRequired", g.getPointsRequired() != null ? g.getPointsRequired() : 0);
                    item.put("stock", stock);
                    item.put("inStock", stock > 0);
                    items.add(item);
                }
            }

            JSONObject result = new JSONObject();
            result.put("gifts", items);
            result.put("returnedCount", items.size());
            return AiToolResults.ok(result);
        } catch (Exception e) {
            log.error("执行 SearchMallGiftsTool 异常", e);
            return AiToolResults.error("检索积分商城礼品列表失败: " + e.getMessage());
        }
    }

    private String text(String val) {
        return val != null ? val : "";
    }
}
