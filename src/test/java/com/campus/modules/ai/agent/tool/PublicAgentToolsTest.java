package com.campus.modules.ai.agent.tool;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import com.campus.modules.activity.entity.Activity;
import com.campus.modules.activity.mapper.ActivityMapper;
import com.campus.modules.activity.mapper.ActivityWaitlistMapper;
import com.campus.modules.activity.mapper.StudentActivityMapper;
import com.campus.modules.ai.action.AiPendingActionService;
import com.campus.modules.ai.action.PendingActionPayload;
import com.campus.modules.ai.action.PendingActionType;
import com.campus.modules.mall.entity.Gift;
import com.campus.modules.mall.mapper.GiftMapper;
import com.campus.modules.student.entity.Student;
import com.campus.modules.student.mapper.StudentMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@DisplayName("Day 3: 公开搜索工具与 HITL 预检工具单元测试")
class PublicAgentToolsTest {

    private ActivityMapper activityMapper;
    private StudentActivityMapper studentActivityMapper;
    private ActivityWaitlistMapper activityWaitlistMapper;
    private GiftMapper giftMapper;
    private StudentMapper studentMapper;
    private AiPendingActionService pendingActionService;

    private SearchOpenActivitiesTool searchOpenActivitiesTool;
    private SearchMallGiftsTool searchMallGiftsTool;
    private PrepareActivitySignupTool prepareActivitySignupTool;
    private PrepareGiftExchangeTool prepareGiftExchangeTool;

    @BeforeEach
    void setUp() {
        activityMapper = mock(ActivityMapper.class);
        studentActivityMapper = mock(StudentActivityMapper.class);
        activityWaitlistMapper = mock(ActivityWaitlistMapper.class);
        giftMapper = mock(GiftMapper.class);
        studentMapper = mock(StudentMapper.class);
        pendingActionService = mock(AiPendingActionService.class);

        searchOpenActivitiesTool = new SearchOpenActivitiesTool(activityMapper);
        searchMallGiftsTool = new SearchMallGiftsTool(giftMapper);
        prepareActivitySignupTool = new PrepareActivitySignupTool(
                activityMapper, studentActivityMapper, activityWaitlistMapper, pendingActionService);
        prepareGiftExchangeTool = new PrepareGiftExchangeTool(
                giftMapper, studentMapper, pendingActionService);
    }

    @Test
    @DisplayName("SearchOpenActivitiesTool: 正确返回开放活动、剩余名额与状态描述")
    void testSearchOpenActivities() {
        Activity act = new Activity();
        act.setId(10L);
        act.setTitle("校园双创分享会");
        act.setCategory("ACADEMIC");
        act.setPoints(30);
        act.setLocationName("学术报告厅");
        act.setStatus(1);
        act.setRegistrationLimit(100);
        act.setParticipantCount(85);
        act.setWaitlistEnabled(1);
        act.setStartTime(LocalDateTime.now().plusDays(1));
        act.setEndTime(LocalDateTime.now().plusDays(2));

        when(activityMapper.selectList(any())).thenReturn(List.of(act));

        String raw = searchOpenActivitiesTool.execute(null, JSON.parseObject("{\"keyword\":\"双创\"}"));
        JSONObject json = JSON.parseObject(raw);

        assertTrue(json.getBooleanValue("success"));
        assertEquals(1, json.getIntValue("returnedCount"));
        JSONObject first = json.getJSONArray("activities").getJSONObject(0);
        assertEquals(10L, first.getLongValue("activityId"));
        assertEquals(15, first.getIntValue("remainingQuota"));
        assertEquals("进行中", first.getString("statusText"));
    }

    @Test
    @DisplayName("SearchMallGiftsTool: 过滤返回商城在架有库存礼品")
    void testSearchMallGifts() {
        Gift gift = new Gift();
        gift.setId(20L);
        gift.setName("校园定制保温杯");
        gift.setDescription("304不锈钢");
        gift.setPointsRequired(120);
        gift.setStock(8);
        gift.setStatus(1);
        gift.setDeleted(0);

        when(giftMapper.selectList(any())).thenReturn(List.of(gift));

        String raw = searchMallGiftsTool.execute(null, JSON.parseObject("{\"keyword\":\"保温杯\",\"maxPoints\":200}"));
        JSONObject json = JSON.parseObject(raw);

        assertTrue(json.getBooleanValue("success"));
        assertEquals(1, json.getIntValue("returnedCount"));
        assertEquals("校园定制保温杯", json.getJSONArray("gifts").getJSONObject(0).getString("name"));
    }

    @Test
    @DisplayName("PrepareActivitySignupTool: 拦截未登录/重复报名，名额满员支持 WAITLIST，正常生成待确认令牌")
    void testPrepareActivitySignupModes() {
        // 1. 未登录拦截
        JSONObject unauth = JSON.parseObject(prepareActivitySignupTool.execute(null, JSON.parseObject("{\"activityId\":10}")));
        assertFalse(unauth.getBooleanValue("success"));

        // 2. 正常名额满员 -> WAITLIST
        Activity act = new Activity();
        act.setId(10L);
        act.setTitle("羽毛球赛");
        act.setPoints(20);
        act.setLocationName("体育馆");
        act.setStatus(1);
        act.setDeleted(0);
        act.setRegistrationLimit(50);
        act.setParticipantCount(50);
        act.setWaitlistEnabled(1);
        act.setStartTime(LocalDateTime.now().plusHours(3));
        act.setEndTime(LocalDateTime.now().plusHours(6));
        when(activityMapper.selectById(10L)).thenReturn(act);
        when(studentActivityMapper.selectCount(any())).thenReturn(0L);
        when(activityWaitlistMapper.selectCount(any())).thenReturn(0L);

        when(pendingActionService.createAction(eq(101L), eq(PendingActionType.ACTIVITY_SIGNUP),
                eq(10L), eq("羽毛球赛"), eq(1), eq(20), anyString(), anyMap()))
                .thenReturn(new PendingActionPayload(
                        "tok_act_1",
                        PendingActionType.ACTIVITY_SIGNUP,
                        101L,
                        10L,
                        "羽毛球赛",
                        1,
                        20,
                        "进入候补排队「羽毛球赛」",
                        Map.of("mode", "WAITLIST"),
                        System.currentTimeMillis() + 180_000L
                ));

        JSONObject ok = JSON.parseObject(prepareActivitySignupTool.execute(101L, JSON.parseObject("{\"activityId\":10}")));
        assertTrue(ok.getBooleanValue("success"));
        assertTrue(ok.getBooleanValue("requiresConfirmation"));
        assertEquals("WAITLIST", ok.getString("mode"));
        assertEquals("tok_act_1", ok.getString("actionToken"));

        // 3. 重复报名拦截
        when(studentActivityMapper.selectCount(any())).thenReturn(1L);
        JSONObject dup = JSON.parseObject(prepareActivitySignupTool.execute(101L, JSON.parseObject("{\"activityId\":10}")));
        assertFalse(dup.getBooleanValue("success"));
        assertTrue(dup.getString("error").contains("重复"));

        // 4. 时间重叠拦截（P2-11 对齐）
        when(studentActivityMapper.selectCount(any())).thenReturn(0L);
        Activity conflictAct = new Activity();
        conflictAct.setId(99L);
        conflictAct.setTitle("春季晨跑健康打卡");
        conflictAct.setStartTime(act.getStartTime().minusHours(1));
        conflictAct.setEndTime(act.getEndTime().plusHours(1));
        when(studentActivityMapper.selectActiveEnrolledActivities(101L, 10L)).thenReturn(List.of(conflictAct));
        JSONObject conflict = JSON.parseObject(prepareActivitySignupTool.execute(101L, JSON.parseObject("{\"activityId\":10}")));
        assertFalse(conflict.getBooleanValue("success"));
        assertTrue(conflict.getString("error").contains("时间冲突"));
        verify(pendingActionService, times(1)).createAction(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    @DisplayName("PrepareGiftExchangeTool: 校验积分余额且严禁向外部大模型暴露学生个人 PII 与精确余额")
    void testPrepareGiftExchangePrivacyAndValidation() {
        Gift gift = new Gift();
        gift.setId(20L);
        gift.setName("文创笔记本");
        gift.setPointsRequired(100);
        gift.setStock(5);
        gift.setStatus(1);
        gift.setDeleted(0);
        when(giftMapper.selectById(20L)).thenReturn(gift);

        Student stu = new Student();
        stu.setId(101L);
        stu.setName("张三隐私姓名");
        stu.setStudentNo("2022999988");
        stu.setPhone("13800138000");
        stu.setCurrentPoints(356);
        stu.setStatus(1);
        stu.setDeleted(0);
        when(studentMapper.selectById(101L)).thenReturn(stu);

        when(pendingActionService.createAction(eq(101L), eq(PendingActionType.GIFT_EXCHANGE),
                eq(20L), eq("文创笔记本"), eq(2), eq(-200), anyString(), anyMap()))
                .thenReturn(new PendingActionPayload(
                        "tok_gift_1",
                        PendingActionType.GIFT_EXCHANGE,
                        101L,
                        20L,
                        "文创笔记本",
                        2,
                        -200,
                        "兑换「文创笔记本」x2 件",
                        Map.of("totalPointsCost", 200),
                        System.currentTimeMillis() + 180_000L
                ));

        String raw = prepareGiftExchangeTool.execute(101L, JSON.parseObject("{\"giftId\":20,\"quantity\":2}"));
        JSONObject ok = JSON.parseObject(raw);
        assertTrue(ok.getBooleanValue("success"));
        assertTrue(ok.getBooleanValue("requiresConfirmation"));
        assertTrue(ok.getBooleanValue("pointsSufficient"));
        assertEquals(200, ok.getIntValue("totalPointsCost"));

        // 严防个人 PII 与精确积分余额泄露给外部大模型
        assertFalse(raw.contains("张三隐私姓名"));
        assertFalse(raw.contains("2022999988"));
        assertFalse(raw.contains("13800138000"));
        assertFalse(raw.contains("356"));

        // 积分不足拦截
        stu.setCurrentPoints(50);
        JSONObject poor = JSON.parseObject(prepareGiftExchangeTool.execute(101L, JSON.parseObject("{\"giftId\":20,\"quantity\":1}")));
        assertFalse(poor.getBooleanValue("success"));
        assertTrue(poor.getString("error").contains("积分不足"));
    }
}
