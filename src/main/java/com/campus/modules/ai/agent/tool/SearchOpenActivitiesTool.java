package com.campus.modules.ai.agent.tool;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.campus.modules.activity.entity.Activity;
import com.campus.modules.activity.mapper.ActivityMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;

/**
 * 公开工具：按关键词、分类或最低积分检索当前可报名或进行中的校园公开活动
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SearchOpenActivitiesTool implements AiTool {

    private static final DateTimeFormatter DATE_TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final ActivityMapper activityMapper;

    @Override
    public String getName() {
        return AiToolEnum.SEARCH_OPEN_ACTIVITIES.getFunctionName();
    }

    @Override
    public String getDescription() {
        return AiToolEnum.SEARCH_OPEN_ACTIVITIES.getDescription();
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
        keywordProp.put("description", "活动名称/地点关键词");
        properties.put("keyword", keywordProp);

        JSONObject categoryProp = new JSONObject();
        categoryProp.put("type", "string");
        categoryProp.put("description", "可选分类");
        JSONArray catEnum = new JSONArray();
        catEnum.add("ACADEMIC");
        catEnum.add("VOLUNTEER");
        catEnum.add("SPORTS");
        catEnum.add("PRACTICE");
        catEnum.add("OTHER");
        categoryProp.put("enum", catEnum);
        properties.put("category", categoryProp);

        JSONObject minPointsProp = new JSONObject();
        minPointsProp.put("type", "integer");
        minPointsProp.put("description", "最低奖励积分");
        properties.put("minPoints", minPointsProp);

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
            String category = arguments != null ? arguments.getString("category") : null;
            Integer minPoints = arguments != null ? arguments.getInteger("minPoints") : null;
            int limit = 5;
            if (arguments != null && arguments.getInteger("limit") != null) {
                int rawLimit = arguments.getInteger("limit");
                if (rawLimit > 0) {
                    limit = Math.min(rawLimit, 10);
                }
            }

            LocalDateTime now = LocalDateTime.now();
            final String kw = keyword;
            LambdaQueryWrapper<Activity> wrapper = new LambdaQueryWrapper<Activity>()
                    .in(Activity::getStatus, List.of(0, 1))
                    .and(w -> w.isNull(Activity::getEndTime).or().gt(Activity::getEndTime, now))
                    .eq(StringUtils.hasText(category), Activity::getCategory, StringUtils.hasText(category) ? category.trim() : null)
                    .ge(minPoints != null && minPoints > 0, Activity::getPoints, minPoints)
                    .and(StringUtils.hasText(kw), w -> w.like(Activity::getTitle, kw)
                            .or().like(Activity::getDescription, kw)
                            .or().like(Activity::getLocationName, kw))
                    .orderByDesc(Activity::getStatus)
                    .orderByAsc(Activity::getStartTime)
                    .last("LIMIT " + limit);

            List<Activity> activities = activityMapper.selectList(wrapper);
            JSONArray items = new JSONArray();
            if (activities != null) {
                for (Activity a : activities) {
                    JSONObject item = new JSONObject();
                    item.put("activityId", a.getId());
                    item.put("title", text(a.getTitle()));
                    item.put("category", text(a.getCategory()));
                    item.put("rewardPoints", a.getPoints() != null ? a.getPoints() : 0);
                    item.put("locationName", text(a.getLocationName()));
                    item.put("startTime", a.getStartTime() != null ? a.getStartTime().format(DATE_TIME_FORMATTER) : "");
                    item.put("endTime", a.getEndTime() != null ? a.getEndTime().format(DATE_TIME_FORMATTER) : "");
                    item.put("status", a.getStatus());
                    item.put("statusText", Integer.valueOf(1).equals(a.getStatus()) ? "进行中" : "即将开始");
                    item.put("waitlistEnabled", Integer.valueOf(1).equals(a.getWaitlistEnabled()));

                    Integer regLimit = a.getRegistrationLimit();
                    int enrolled = a.getParticipantCount() != null ? a.getParticipantCount() : 0;
                    if (regLimit == null || regLimit <= 0) {
                        item.put("remainingQuota", null);
                        item.put("quotaText", "不限名额");
                    } else {
                        int remaining = Math.max(0, regLimit - enrolled);
                        item.put("remainingQuota", remaining);
                        item.put("quotaText", remaining > 0 ? "剩余 " + remaining + " 名额" : "已满员");
                    }
                    items.add(item);
                }
            }

            JSONObject result = new JSONObject();
            result.put("activities", items);
            result.put("returnedCount", items.size());
            return AiToolResults.ok(result);
        } catch (Exception e) {
            log.error("执行 SearchOpenActivitiesTool 异常", e);
            return AiToolResults.error("检索开放活动列表失败: " + e.getMessage());
        }
    }

    private String text(String val) {
        return val != null ? val : "";
    }
}
