package com.campus.modules.activity;

import com.campus.common.auth.AuthUtil;
import com.campus.common.exception.BusinessException;
import com.campus.modules.activity.chain.CheckinChainPipeline;
import com.campus.modules.activity.dto.ActivitySignupDTO;
import com.campus.modules.activity.dto.ActivitySignupVO;
import com.campus.modules.activity.entity.Activity;
import com.campus.modules.activity.entity.ActivityWaitlist;
import com.campus.modules.activity.entity.StudentActivity;
import com.campus.modules.activity.enums.ActivityStatus;
import com.campus.modules.activity.enums.ActivityWaitlistStatus;
import com.campus.modules.activity.enums.StudentActivityStatus;
import com.campus.modules.activity.mapper.ActivityCheckinCodeMapper;
import com.campus.modules.activity.mapper.ActivityMapper;
import com.campus.modules.activity.mapper.ActivityWaitlistMapper;
import com.campus.modules.activity.mapper.StudentActivityMapper;
import com.campus.modules.activity.service.ActivityCacheService;
import com.campus.modules.activity.service.impl.StudentActivityServiceImpl;
import com.campus.modules.certificate.service.CertificateService;
import com.campus.modules.student.service.StudentScoreService;
import com.campus.modules.system.service.SysNoticeService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.Mock;
import org.mockito.MockedStatic;
import org.mockito.MockitoAnnotations;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 针对校园活动报名与候补转正 4 大并发/边界问题的专项防护验证测试：
 * 1. P1-1: 并发取消报名导致快照读重复递补同一位候补学生 (Duplicate Promotion via Snapshot Read in RR)
 * 2. P1-2: 退出候补与取消报名递补并发覆盖 (Cancel Waitlist vs. Promotion Overwrite)
 * 3. P2-3: 递补时并发时间冲突校验 (Time Conflict Race Condition on Candidate B)
 * 4. P2-4: 管理员活动扩容后候补名额被外部直接报名抢占 (Admin Activity Capacity Expansion Waitlist Bypass)
 */
@DisplayName("活动报名与候补转正 4 大并发问题深度防御测试")
class ActivityWaitlistConcurrencyFixTest {

    private static final Long ACTIVITY_ID = 100L;
    private static final Long CANCEL_STUDENT_ID = 50L;
    private static final Long CANDIDATE_B_ID = 60L;
    private static final Long CANDIDATE_C_ID = 70L;
    private static final Long NEW_STUDENT_ID = 80L;

    @Mock
    private ActivityMapper activityMapper;
    @Mock
    private ActivityWaitlistMapper waitlistMapper;
    @Mock
    private ActivityCheckinCodeMapper codeMapper;
    @Mock
    private StudentActivityMapper studentActivityMapper;
    @Mock
    private StudentScoreService studentScoreService;
    @Mock
    private RedissonClient redissonClient;
    @Mock
    private RabbitTemplate rabbitTemplate;
    @Mock
    private CertificateService certificateService;
    @Mock
    private ActivityCacheService activityCacheService;
    @Mock
    private SysNoticeService sysNoticeService;
    @Mock
    private TransactionTemplate transactionTemplate;
    @Mock
    private CheckinChainPipeline checkinChainPipeline;
    @Mock
    private RLock defaultLock;
    @Mock
    private RLock candidateLock;

    private AutoCloseable mocks;
    private MockedStatic<AuthUtil> authUtil;
    private StudentActivityServiceImpl service;

    @BeforeEach
    void setUp() throws Exception {
        mocks = MockitoAnnotations.openMocks(this);
        authUtil = mockStatic(AuthUtil.class);
        authUtil.when(AuthUtil::requireStudentId).thenReturn(CANCEL_STUDENT_ID);

        when(transactionTemplate.execute(ArgumentMatchers.<TransactionCallback<Object>>any())).thenAnswer(invocation -> {
            TransactionCallback<?> callback = invocation.getArgument(0);
            TransactionStatus status = new SimpleTransactionStatus();
            return callback.doInTransaction(status);
        });

        when(redissonClient.getLock(anyString())).thenReturn(defaultLock);
        when(defaultLock.tryLock(anyLong(), any(TimeUnit.class))).thenReturn(true);
        when(defaultLock.isHeldByCurrentThread()).thenReturn(true);

        when(candidateLock.tryLock(anyLong(), any(TimeUnit.class))).thenReturn(true);
        when(candidateLock.isHeldByCurrentThread()).thenReturn(true);

        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.initSynchronization();
        }

        service = new StudentActivityServiceImpl(
                activityMapper, waitlistMapper, codeMapper, studentScoreService,
                redissonClient, rabbitTemplate, certificateService, activityCacheService,
                transactionTemplate, checkinChainPipeline, sysNoticeService, null);
        ReflectionTestUtils.setField(service, "baseMapper", studentActivityMapper);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.clearSynchronization();
        }
        authUtil.close();
        mocks.close();
    }

    private Activity buildActivity(Long id, int limit, int count) {
        Activity a = new Activity();
        a.setId(id);
        a.setTitle("并发测试活动");
        a.setRegistrationLimit(limit);
        a.setParticipantCount(count);
        a.setStatus(ActivityStatus.NOT_STARTED.getCode());
        a.setStartTime(LocalDateTime.now().plusDays(1).withHour(10));
        a.setEndTime(LocalDateTime.now().plusDays(1).withHour(12));
        a.setWaitlistEnabled(1);
        a.setDeleted(0);
        return a;
    }

    private StudentActivity buildStudentActivity(Long sid, Long aid, StudentActivityStatus status) {
        StudentActivity sa = new StudentActivity();
        sa.setId(1000L + sid);
        sa.setStudentId(sid);
        sa.setActivityId(aid);
        sa.setStatus(status.getCode());
        sa.setSignupTime(LocalDateTime.now());
        sa.setDeleted(0);
        return sa;
    }

    private ActivityWaitlist buildWaitlist(Long id, Long sid, Long aid, int queueNum, ActivityWaitlistStatus status) {
        ActivityWaitlist w = new ActivityWaitlist();
        w.setId(id);
        w.setStudentId(sid);
        w.setActivityId(aid);
        w.setQueueNumber(queueNum);
        w.setStatus(status.getCode());
        w.setWaitTime(LocalDateTime.now().minusMinutes(10));
        w.setDeleted(0);
        return w;
    }

    // ────────────────────────── P1-1: 并发取消报名防快照读重复递补 ──────────────────────────

    @Test
    @DisplayName("P1-1: 取消报名递补时，通过当前读加锁获取候补队首及报名记录，确保顺序递补不同候选人")
    void testP1_1_DuplicatePromotionPrevention_ViaLockingCurrentRead() {
        // 当前取消的学生 A
        StudentActivity enrolledA = buildStudentActivity(CANCEL_STUDENT_ID, ACTIVITY_ID, StudentActivityStatus.REGISTERED);
        when(studentActivityMapper.selectOne(any(), anyBoolean())).thenReturn(enrolledA, (StudentActivity) null);
        when(studentActivityMapper.updateById(any(StudentActivity.class))).thenReturn(1);

        Activity activity = buildActivity(ACTIVITY_ID, 10, 10);
        when(activityMapper.selectById(ACTIVITY_ID)).thenReturn(activity);
        when(activityMapper.decrementParticipant(ACTIVITY_ID)).thenReturn(1);
        when(activityMapper.incrementParticipantIfAvailable(ACTIVITY_ID)).thenReturn(1);

        // 候补队首候选人 B
        ActivityWaitlist waitlistB = buildWaitlist(201L, CANDIDATE_B_ID, ACTIVITY_ID, 1, ActivityWaitlistStatus.WAITING);
        // 第一次查候补队首返回候选人 B，后续返回 null
        when(waitlistMapper.selectOne(any())).thenReturn(waitlistB, (ActivityWaitlist) null);
        when(waitlistMapper.updateById(any(ActivityWaitlist.class))).thenReturn(1);

        String result = service.cancelSignup(ACTIVITY_ID);

        assertEquals("已取消报名", result);
        assertEquals(StudentActivityStatus.CANCELLED.getCode(), enrolledA.getStatus());
        verify(activityMapper).decrementParticipant(ACTIVITY_ID);

        // 验证候选人 B 成功递补转正
        assertEquals(ActivityWaitlistStatus.PROMOTED.getCode(), waitlistB.getStatus());
        assertNotNull(waitlistB.getPromotedTime());
        verify(waitlistMapper).updateById(waitlistB);

        // 验证新插入的正式报名记录
        ArgumentCaptor<StudentActivity> captor = ArgumentCaptor.forClass(StudentActivity.class);
        verify(studentActivityMapper).insert(captor.capture());
        assertEquals(CANDIDATE_B_ID, captor.getValue().getStudentId());
        assertEquals(StudentActivityStatus.REGISTERED.getCode(), captor.getValue().getStatus());
    }

    // ────────────────────────── P1-2: 退出候补与取消递补并发 CAS 覆盖防护 ──────────────────────────

    @Test
    @DisplayName("P1-2: 候选人 B 并发退出候补时 CAS 更新返回 0，递补链路安全回退名额并顺延递补候选人 C")
    void testP1_2_CancelWaitlistVsPromotionCasOverwrite() {
        StudentActivity enrolledA = buildStudentActivity(CANCEL_STUDENT_ID, ACTIVITY_ID, StudentActivityStatus.REGISTERED);
        when(studentActivityMapper.selectOne(any(), anyBoolean())).thenReturn(enrolledA, (StudentActivity) null);
        when(studentActivityMapper.updateById(any(StudentActivity.class))).thenReturn(1);

        Activity activity = buildActivity(ACTIVITY_ID, 10, 10);
        when(activityMapper.selectById(ACTIVITY_ID)).thenReturn(activity);
        when(activityMapper.decrementParticipant(ACTIVITY_ID)).thenReturn(1);
        when(activityMapper.incrementParticipantIfAvailable(ACTIVITY_ID)).thenReturn(1);

        ActivityWaitlist waitlistB = buildWaitlist(201L, CANDIDATE_B_ID, ACTIVITY_ID, 1, ActivityWaitlistStatus.WAITING);
        ActivityWaitlist waitlistC = buildWaitlist(202L, CANDIDATE_C_ID, ACTIVITY_ID, 2, ActivityWaitlistStatus.WAITING);

        // 依次返回 B, C, null
        when(waitlistMapper.selectOne(any())).thenReturn(waitlistB, waitlistC, (ActivityWaitlist) null);

        // 模拟 B 在更新时因已并发退出候补（DB中 status!=1），CAS 更新返回 0；C 的 CAS 更新成功返回 1
        when(waitlistMapper.updateById(waitlistB)).thenReturn(0);
        when(waitlistMapper.updateById(waitlistC)).thenReturn(1);

        String result = service.cancelSignup(ACTIVITY_ID);

        assertEquals("已取消报名", result);

        // B 状态更新失败时应调用 decrementParticipant 回退预留名额
        verify(activityMapper, atLeast(2)).decrementParticipant(ACTIVITY_ID);

        // 验证 C 递补成功
        assertEquals(ActivityWaitlistStatus.PROMOTED.getCode(), waitlistC.getStatus());
        ArgumentCaptor<StudentActivity> captor = ArgumentCaptor.forClass(StudentActivity.class);
        verify(studentActivityMapper).insert(captor.capture());
        assertEquals(CANDIDATE_C_ID, captor.getValue().getStudentId());
        assertEquals(StudentActivityStatus.REGISTERED.getCode(), captor.getValue().getStatus());
    }

    @Test
    @DisplayName("P1-2: 候补学生本人退出候补时若已在并发中被转正，CAS 更新返回 0 应抛出异常杜绝状态破坏")
    void testP1_2_StudentCancelWaitlist_FailsWhenAlreadyPromoted() {
        authUtil.when(AuthUtil::requireStudentId).thenReturn(CANDIDATE_B_ID);
        // 本人查无正式报名记录
        when(studentActivityMapper.selectOne(any(), anyBoolean())).thenReturn(null);

        ActivityWaitlist waitlistB = buildWaitlist(201L, CANDIDATE_B_ID, ACTIVITY_ID, 1, ActivityWaitlistStatus.WAITING);
        when(waitlistMapper.selectOne(any())).thenReturn(waitlistB);

        // 并发转正导致 DB 状态不再为 WAITING，CAS updateById 返回 0
        when(waitlistMapper.updateById(any(ActivityWaitlist.class))).thenReturn(0);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.cancelSignup(ACTIVITY_ID));
        assertEquals(400, ex.getCode());
        assertEquals("未找到有效报名记录", ex.getMessage());
    }

    // ────────────────────────── P2-3: 递补时并发时间冲突校验与安全加锁 ──────────────────────────

    @Test
    @DisplayName("P2-3: 递补时候选人 B 正在并发执行其他报名（持有学生锁），tryLock 超时应安全保留在队首暂不消费名额")
    void testP2_3_TimeConflictRace_LockBusyRetainsQueueHead() throws Exception {
        StudentActivity enrolledA = buildStudentActivity(CANCEL_STUDENT_ID, ACTIVITY_ID, StudentActivityStatus.REGISTERED);
        when(studentActivityMapper.selectOne(any(), anyBoolean())).thenReturn(enrolledA);
        when(studentActivityMapper.updateById(any(StudentActivity.class))).thenReturn(1);

        Activity activity = buildActivity(ACTIVITY_ID, 10, 10);
        when(activityMapper.selectById(ACTIVITY_ID)).thenReturn(activity);
        when(activityMapper.decrementParticipant(ACTIVITY_ID)).thenReturn(1);

        ActivityWaitlist waitlistB = buildWaitlist(201L, CANDIDATE_B_ID, ACTIVITY_ID, 1, ActivityWaitlistStatus.WAITING);
        when(waitlistMapper.selectOne(any())).thenReturn(waitlistB);

        // 模拟候选人 B 的学生锁被占用
        when(redissonClient.getLock("student:signup:" + CANDIDATE_B_ID)).thenReturn(candidateLock);
        when(candidateLock.tryLock(anyLong(), any(TimeUnit.class))).thenReturn(false);

        String result = service.cancelSignup(ACTIVITY_ID);

        assertEquals("已取消报名", result);
        // B 未被消耗，也未被取消，保持队首
        verify(waitlistMapper, never()).updateById(any(ActivityWaitlist.class));
        verify(activityMapper, never()).incrementParticipantIfAvailable(any());
        verify(studentActivityMapper, never()).insert(any(StudentActivity.class));
    }

    @Test
    @DisplayName("P2-3: 递补时安全持有候选人锁并检测到时间重叠冲突，自动取消候选人 B 并顺延递补候选人 C，锁正确释放")
    void testP2_3_TimeConflictDetected_CancelsCandidateAndPromotesNext() {
        StudentActivity enrolledA = buildStudentActivity(CANCEL_STUDENT_ID, ACTIVITY_ID, StudentActivityStatus.REGISTERED);
        when(studentActivityMapper.selectOne(any(), anyBoolean())).thenReturn(enrolledA, (StudentActivity) null);
        when(studentActivityMapper.updateById(any(StudentActivity.class))).thenReturn(1);

        Activity activity = buildActivity(ACTIVITY_ID, 10, 10);
        when(activityMapper.selectById(ACTIVITY_ID)).thenReturn(activity);
        when(activityMapper.decrementParticipant(ACTIVITY_ID)).thenReturn(1);
        when(activityMapper.incrementParticipantIfAvailable(ACTIVITY_ID)).thenReturn(1);

        ActivityWaitlist waitlistB = buildWaitlist(201L, CANDIDATE_B_ID, ACTIVITY_ID, 1, ActivityWaitlistStatus.WAITING);
        ActivityWaitlist waitlistC = buildWaitlist(202L, CANDIDATE_C_ID, ACTIVITY_ID, 2, ActivityWaitlistStatus.WAITING);
        when(waitlistMapper.selectOne(any())).thenReturn(waitlistB, waitlistC, (ActivityWaitlist) null);

        // 候选人 B 存在时间重叠的已报名活动
        Activity conflictAct = buildActivity(999L, 10, 5);
        conflictAct.setStartTime(activity.getStartTime().plusMinutes(10));
        conflictAct.setEndTime(activity.getEndTime().plusMinutes(10));
        when(studentActivityMapper.selectActiveEnrolledActivities(eq(CANDIDATE_B_ID), eq(ACTIVITY_ID)))
                .thenReturn(List.of(conflictAct));

        // 候选人 C 无冲突
        when(studentActivityMapper.selectActiveEnrolledActivities(eq(CANDIDATE_C_ID), eq(ACTIVITY_ID)))
                .thenReturn(List.of());

        when(waitlistMapper.updateById(any(ActivityWaitlist.class))).thenReturn(1);

        String result = service.cancelSignup(ACTIVITY_ID);

        assertEquals("已取消报名", result);
        // B 被标记为 CANCELLED (3)
        assertEquals(ActivityWaitlistStatus.CANCELLED.getCode(), waitlistB.getStatus());
        // C 被递补转正 (2)
        assertEquals(ActivityWaitlistStatus.PROMOTED.getCode(), waitlistC.getStatus());

        ArgumentCaptor<StudentActivity> captor = ArgumentCaptor.forClass(StudentActivity.class);
        verify(studentActivityMapper).insert(captor.capture());
        assertEquals(CANDIDATE_C_ID, captor.getValue().getStudentId());
    }

    // ────────────────────────── P2-4: 候补名额防外部直接报名抢占 ──────────────────────────

    @Test
    @DisplayName("P2-4: 活动开启候补且已有候补者时，外部学生直接报名不得抢占名额，优先触发递补并将外部学生放入候补队尾")
    void testP2_4_DirectSignup_CannotBypassActiveWaitlist() {
        authUtil.when(AuthUtil::requireStudentId).thenReturn(NEW_STUDENT_ID);

        // 活动扩容为 10 人，当前报名 8 人（有 2 个空缺），但候补队列中已有候选人 B、C 在排队
        Activity activity = buildActivity(ACTIVITY_ID, 10, 8);
        when(activityMapper.selectById(ACTIVITY_ID)).thenReturn(activity);
        when(studentActivityMapper.selectOne(any(), anyBoolean())).thenReturn(null);

        // 外部学生未在候补队列中
        when(waitlistMapper.selectOne(any())).thenReturn(null);

        // 候补队列中有 2 位等待者
        when(waitlistMapper.selectCount(any())).thenReturn(2L);

        // 模拟进入候补队尾
        when(waitlistMapper.selectTailQueueNumberForUpdate(ACTIVITY_ID)).thenReturn(2);
        when(waitlistMapper.countActiveAheadForUpdate(ACTIVITY_ID, 3)).thenReturn(3L);
        when(waitlistMapper.insert(any(ActivityWaitlist.class))).thenReturn(1);

        ActivitySignupDTO dto = new ActivitySignupDTO();
        dto.setActivityId(ACTIVITY_ID);

        ActivitySignupVO vo = service.signup(dto);

        // 验证外部学生直接被排入候补队列，排第 3 位
        assertTrue(vo.isWaitlist());
        assertEquals("WAITLIST", vo.getStatus());
        assertEquals(3, vo.getQueueNumber());

        // 验证未给外部学生生成正式报名记录
        verify(studentActivityMapper, never()).insert(any(StudentActivity.class));
    }

    @Test
    @DisplayName("P2-4: 扩容名额大于候补人数时，候补全部转正后剩余空缺允许外部学生直接成功正式报名")
    void testP2_4_DirectSignup_SucceedsWhenAllWaitlistPromotedAndSeatsRemain() {
        authUtil.when(AuthUtil::requireStudentId).thenReturn(NEW_STUDENT_ID);

        Activity activity = buildActivity(ACTIVITY_ID, 10, 8);
        when(activityMapper.selectById(ACTIVITY_ID)).thenReturn(activity);
        when(studentActivityMapper.selectOne(any(), anyBoolean())).thenReturn(null);
        when(waitlistMapper.selectOne(any())).thenReturn(null);

        // 第一次检测有 1 位候补者，promote 递补后剩余 0 位
        when(waitlistMapper.selectCount(any())).thenReturn(1L, 0L);
        when(activityMapper.incrementParticipantIfAvailable(ACTIVITY_ID)).thenReturn(1);
        when(studentActivityMapper.insert(any(StudentActivity.class))).thenReturn(1);

        ActivitySignupDTO dto = new ActivitySignupDTO();
        dto.setActivityId(ACTIVITY_ID);

        ActivitySignupVO vo = service.signup(dto);

        // 外部学生直接转正
        assertFalse(vo.isWaitlist());
        assertEquals("ENROLLED", vo.getStatus());
        verify(studentActivityMapper).insert(any(StudentActivity.class));
    }

    @Test
    @DisplayName("P2-4防御加固: 活动已结束/归档且仍有未处理候补时，外部学生报名严禁塞入候补队列，必须拒绝")
    void testP2_4_ClosedActivityWithWaitlist_RejectsExternalSignupWithExpiredError() {
        authUtil.when(AuthUtil::requireStudentId).thenReturn(NEW_STUDENT_ID);

        // 活动已归档(status=3)或结束，但候补队列中仍有残留等待记录
        Activity closedAct = buildActivity(ACTIVITY_ID, 10, 10);
        closedAct.setStatus(ActivityStatus.CLOSED.getCode());
        when(activityMapper.selectById(ACTIVITY_ID)).thenReturn(closedAct);
        when(studentActivityMapper.selectOne(any(), anyBoolean())).thenReturn(null);
        when(waitlistMapper.selectOne(any())).thenReturn(null);

        // 候补队列中仍有残留 1 位
        when(waitlistMapper.selectCount(any())).thenReturn(1L);

        ActivitySignupDTO dto = new ActivitySignupDTO();
        dto.setActivityId(ACTIVITY_ID);

        BusinessException ex = assertThrows(BusinessException.class, () -> service.signup(dto));
        assertEquals(com.campus.common.result.ResultCode.ACTIVITY_EXPIRED.getCode(), ex.getCode());
        assertEquals("活动未开始或已结束", ex.getMessage());

        // 严禁塞入候补或分配序号
        verify(waitlistMapper, never()).insert(any(ActivityWaitlist.class));
        verify(studentActivityMapper, never()).insert(any(StudentActivity.class));
    }

    @Test
    @DisplayName("P1-2防御加固: 学生重新进入候补队列时，必须更新 wait_time 时间戳")
    void testP1_2_RejoiningWaitlist_UpdatesWaitTimeCorrectly() {
        authUtil.when(AuthUtil::requireStudentId).thenReturn(NEW_STUDENT_ID);

        Activity activity = buildActivity(ACTIVITY_ID, 10, 10);
        when(activityMapper.selectById(ACTIVITY_ID)).thenReturn(activity);
        when(studentActivityMapper.selectOne(any(), anyBoolean())).thenReturn(null);

        // 学生之前曾取消过候补(status=3)
        ActivityWaitlist previousWaitlist = buildWaitlist(205L, NEW_STUDENT_ID, ACTIVITY_ID, 5, ActivityWaitlistStatus.CANCELLED);
        LocalDateTime oldWaitTime = previousWaitlist.getWaitTime();
        when(waitlistMapper.selectOne(any())).thenReturn(previousWaitlist);

        // 当前候补队列中有其他人
        when(waitlistMapper.selectCount(any())).thenReturn(1L);
        when(waitlistMapper.selectTailQueueNumberForUpdate(ACTIVITY_ID)).thenReturn(2);
        when(waitlistMapper.countActiveAheadForUpdate(ACTIVITY_ID, 3)).thenReturn(2L);
        when(waitlistMapper.updateById(any(ActivityWaitlist.class))).thenReturn(1);

        ActivitySignupDTO dto = new ActivitySignupDTO();
        dto.setActivityId(ACTIVITY_ID);

        ActivitySignupVO vo = service.signup(dto);

        assertTrue(vo.isWaitlist());
        assertEquals("WAITLIST", vo.getStatus());

        ArgumentCaptor<ActivityWaitlist> captor = ArgumentCaptor.forClass(ActivityWaitlist.class);
        verify(waitlistMapper).updateById(captor.capture());
        ActivityWaitlist updated = captor.getValue();
        assertEquals(ActivityWaitlistStatus.WAITING.getCode(), updated.getStatus());
        assertNotNull(updated.getWaitTime());
        assertTrue(updated.getWaitTime().isAfter(oldWaitTime), "重新入队必须刷新 waitTime");
    }
}
