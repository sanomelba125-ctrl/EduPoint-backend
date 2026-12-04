package com.campus.modules.ai.agent.tool;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.campus.modules.activity.entity.Activity;
import com.campus.modules.activity.entity.ActivityWaitlist;
import com.campus.modules.activity.entity.StudentActivity;
import com.campus.modules.activity.mapper.ActivityMapper;
import com.campus.modules.activity.mapper.ActivityWaitlistMapper;
import com.campus.modules.activity.mapper.StudentActivityMapper;
import com.campus.modules.ai.action.AiPendingActionService;
import com.campus.modules.ai.action.PendingActionPayload;
import com.campus.modules.ai.action.PendingActionType;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 公开动作预检工具：预检活动报名资格并生成 HITL 待确认卡片（不直接写库）
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PrepareActivitySignupTool implements AiTool {

    private static final DateTimeFormatter DATE_TIME_FORMATTER = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final ActivityMapper activityMapper;
    private final StudentActivityMapper studentActivityMapper;
    private final ActivityWaitlistMapper activityWaitlistMapper;
    private final AiPendingActionService pendingActionService;

    @Override
    public String getName() {
        return AiToolEnum.PREPARE_ACTIVITY_SIGNUP.getFunctionName();
    }

    @Override
    public String getDescription() {
        return AiToolEnum.PREPARE_ACTIVITY_SIGNUP.getDescription();
    }

    @Override
    public JSONObject getToolDefinition() {
        JSONObject function = new JSONObject();
        function.put("name", getName());
        function.put("description", getDescription());

        JSONObject parameters = new JSONObject();
        parameters.put("type", "object");

        JSONObject properties = new JSONObject();
        JSONObject activityIdProp = new JSONObject();
        activityIdProp.put("type", "integer");
        activityIdProp.put("description", "活动ID(可先查search_open_activities)");
        properties.put("activityId", activityIdProp);
        parameters.put("properties", properties);

        JSONArray required = new JSONArray();
        required.add("activityId");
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
        if (studentId == null) {
            return AiToolResults.error("请先登录学生账号后再发起活动报名");
        }
        Long activityId = arguments != null ? arguments.getLong("activityId") : null;
        if (activityId == null || activityId <= 0) {
            return AiToolResults.error("请先提供明确的活动 ID（可先搜索开放活动列表）");
        }

        try {
            Activity activity = activityMapper.selectById(activityId);
            if (activity == null || Integer.valueOf(1).equals(activity.getDeleted())) {
                return AiToolResults.error("目标活动不存在或已删除");
            }
            Integer status = activity.getStatus();
            if (status == null || (status != 0 && status != 1)
                    || (activity.getEndTime() != null && !activity.getEndTime().isAfter(LocalDateTime.now()))) {
                return AiToolResults.error("该活动当前未开放报名或已结束");
            }

            Long enrolledCount = studentActivityMapper.selectCount(new LambdaQueryWrapper<StudentActivity>()
                    .eq(StudentActivity::getStudentId, studentId)
                    .eq(StudentActivity::getActivityId, activityId)
                    .in(StudentActivity::getStatus, List.of(1, 2))
                    .eq(StudentActivity::getDeleted, 0));
            if (enrolledCount != null && enrolledCount > 0) {
                return AiToolResults.error("你已报名或已完成该活动，无需重复报名");
            }

            Long waitingCount = activityWaitlistMapper.selectCount(new LambdaQueryWrapper<ActivityWaitlist>()
                    .eq(ActivityWaitlist::getStudentId, studentId)
                    .eq(ActivityWaitlist::getActivityId, activityId)
                    .eq(ActivityWaitlist::getStatus, 1)
                    .eq(ActivityWaitlist::getDeleted, 0));
            if (waitingCount != null && waitingCount > 0) {
                return AiToolResults.error("你已在该活动的候补排队队列中，请勿重复提交");
            }

            if (activity.getStartTime() != null && activity.getEndTime() != null) {
                List<Activity> enrolledActivities = studentActivityMapper.selectActiveEnrolledActivities(studentId, activityId);
                if (enrolledActivities != null) {
                    for (Activity other : enrolledActivities) {
                        if (other.getStartTime() != null && other.getEndTime() != null) {
                            boolean overlap = activity.getStartTime().isBefore(other.getEndTime())
                                    && activity.getEndTime().isAfter(other.getStartTime());
                            if (overlap) {
                                return AiToolResults.error(String.format(
                                        "该活动时间与你已报名的活动「%s」存在时间冲突，不可兼报", other.getTitle()));
                            }
                        }
                    }
                }
            }

            Integer regLimit = activity.getRegistrationLimit();
            int participantCount = activity.getParticipantCount() != null ? activity.getParticipantCount() : 0;
            String mode = "DIRECT";
            if (regLimit != null && regLimit > 0 && participantCount >= regLimit) {
                if (Integer.valueOf(1).equals(activity.getWaitlistEnabled())) {
                    mode = "WAITLIST";
                } else {
                    return AiToolResults.error("该活动正式名额已满且未开启候补队列");
                }
            }

            int rewardPoints = activity.getPoints() != null ? activity.getPoints() : 0;
            String startTimeText = activity.getStartTime() != null ? activity.getStartTime().format(DATE_TIME_FORMATTER) : "待定";
            String locationText = activity.getLocationName() != null ? activity.getLocationName() : "";
            String modeText = "WAITLIST".equals(mode) ? "进入候补排队" : "正式报名";

            Map<String, Object> details = new LinkedHashMap<>();
            details.put("activityId", activityId);
            details.put("locationName", locationText);
            details.put("startTime", startTimeText);
            details.put("rewardPoints", rewardPoints);
            details.put("mode", mode);

            String summary = String.format("%s「%s」（地点：%s，开始时间：%s，完成奖励 %d 积分）",
                    modeText, activity.getTitle(), locationText.isEmpty() ? "待定" : locationText, startTimeText, rewardPoints);

            PendingActionPayload pending = pendingActionService.createAction(
                    studentId,
                    PendingActionType.ACTIVITY_SIGNUP,
                    activityId,
                    activity.getTitle(),
                    1,
                    rewardPoints,
                    summary,
                    details
            );

            long expiresInSeconds = Math.max(1L, (pending.expiresAtEpochMs() - System.currentTimeMillis()) / 1000L);
            JSONObject result = new JSONObject();
            result.put("requiresConfirmation", true);
            result.put("actionToken", pending.actionToken());
            result.put("actionType", PendingActionType.ACTIVITY_SIGNUP.name());
            result.put("expiresInSeconds", expiresInSeconds);
            result.put("targetId", activityId);
            result.put("targetTitle", activity.getTitle());
            result.put("summary", summary);
            result.put("rewardPoints", rewardPoints);
            result.put("mode", mode);
            result.put("details", details);
            return AiToolResults.ok(result);
        } catch (Exception e) {
            log.error("执行 PrepareActivitySignupTool 异常: activityId={}", activityId, e);
            return AiToolResults.error("活动报名预检失败: " + e.getMessage());
        }
    }
}
