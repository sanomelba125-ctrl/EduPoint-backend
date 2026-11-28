package com.campus.modules.activity.service.impl;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.campus.common.auth.AuthUtil;
import com.campus.common.exception.BusinessException;
import com.campus.common.result.ResultCode;
import com.campus.config.RabbitMqConfig;
import com.campus.modules.activity.dto.*;
import com.campus.modules.activity.entity.*;
import com.campus.modules.activity.enums.ActivityStatus;
import com.campus.modules.activity.enums.ActivityWaitlistStatus;
import com.campus.modules.activity.enums.StudentActivityStatus;
import com.campus.modules.certificate.enums.CertificateStatus;
import com.campus.modules.activity.mapper.*;
import com.campus.modules.activity.service.StudentActivityService;
import com.campus.modules.activity.service.ActivityCacheService;
import com.campus.modules.student.service.StudentScoreService;
import com.campus.modules.certificate.entity.Certificate;
import com.campus.modules.certificate.service.CertificateService;
import com.campus.modules.certificate.service.CertificateRenderService;
import com.campus.modules.system.service.SysNoticeService;
import lombok.extern.slf4j.Slf4j;
import org.redisson.api.RLock;
import org.redisson.api.RedissonClient;
import com.campus.modules.activity.chain.CheckinChainPipeline;
import com.campus.modules.activity.chain.CheckinContext;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.TimeUnit;

@Slf4j @Service
public class StudentActivityServiceImpl extends ServiceImpl<StudentActivityMapper, StudentActivity> implements StudentActivityService {
    private final ActivityMapper activityMapper;
    private final ActivityWaitlistMapper waitlistMapper;
    private final ActivityCheckinCodeMapper codeMapper;
    private final StudentScoreService studentScoreService;
    private final RedissonClient redissonClient;
    private final RabbitTemplate rabbitTemplate;
    private final CertificateService certificateService;
    private final ActivityCacheService activityCacheService;
    private final TransactionTemplate transactionTemplate;
    private final CheckinChainPipeline checkinChainPipeline;
    private final SysNoticeService sysNoticeService;
    private final CertificateRenderService certificateRenderService;
    private static final long LOCK_WAIT_SECONDS = 5L;

    @Autowired
    public StudentActivityServiceImpl(ActivityMapper activityMapper,
                                      ActivityWaitlistMapper waitlistMapper,
                                      ActivityCheckinCodeMapper codeMapper,
                                      StudentScoreService studentScoreService,
                                      RedissonClient redissonClient,
                                      RabbitTemplate rabbitTemplate,
                                      CertificateService certificateService,
                                      ActivityCacheService activityCacheService,
                                      TransactionTemplate transactionTemplate,
                                      CheckinChainPipeline checkinChainPipeline,
                                      SysNoticeService sysNoticeService,
                                      CertificateRenderService certificateRenderService) {
        this.activityMapper = activityMapper;
        this.waitlistMapper = waitlistMapper;
        this.codeMapper = codeMapper;
        this.studentScoreService = studentScoreService;
        this.redissonClient = redissonClient;
        this.rabbitTemplate = rabbitTemplate;
        this.certificateService = certificateService;
        this.activityCacheService = activityCacheService;
        this.transactionTemplate = transactionTemplate;
        this.checkinChainPipeline = Objects.requireNonNull(checkinChainPipeline, "checkinChainPipeline must not be null");
        this.sysNoticeService = sysNoticeService;
        this.certificateRenderService = certificateRenderService;
    }

    public StudentActivityServiceImpl(ActivityMapper activityMapper,
                                      ActivityWaitlistMapper waitlistMapper,
                                      ActivityCheckinCodeMapper codeMapper,
                                      StudentScoreService studentScoreService,
                                      RedissonClient redissonClient,
                                      RabbitTemplate rabbitTemplate,
                                      CertificateService certificateService,
                                      ActivityCacheService activityCacheService,
                                      TransactionTemplate transactionTemplate,
                                      CheckinChainPipeline checkinChainPipeline,
                                      SysNoticeService sysNoticeService) {
        this(activityMapper, waitlistMapper, codeMapper, studentScoreService, redissonClient,
                rabbitTemplate, certificateService, activityCacheService, transactionTemplate, checkinChainPipeline, sysNoticeService, null);
    }

    public StudentActivityServiceImpl(ActivityMapper activityMapper,
                                      ActivityWaitlistMapper waitlistMapper,
                                      ActivityCheckinCodeMapper codeMapper,
                                      StudentScoreService studentScoreService,
                                      RedissonClient redissonClient,
                                      RabbitTemplate rabbitTemplate,
                                      CertificateService certificateService,
                                      ActivityCacheService activityCacheService,
                                      TransactionTemplate transactionTemplate,
                                      CheckinChainPipeline checkinChainPipeline) {
        this(activityMapper, waitlistMapper, codeMapper, studentScoreService, redissonClient,
                rabbitTemplate, certificateService, activityCacheService, transactionTemplate, checkinChainPipeline, null, null);
    }

    @Override
    public ActivitySignupVO signup(ActivitySignupDTO dto) {
        Long sid = currentStudentId();
        Long aid = dto.getActivityId();
        return withLock("student:signup:" + sid, () -> transactionTemplate.execute(status -> {
            Activity a = activityMapper.selectById(aid);
            if (a == null || Objects.equals(a.getDeleted(), 1)) {
                throw new BusinessException(ResultCode.NOT_FOUND.getCode(), "活动不存在");
            }
            if (!isActivityOpenForSignup(a)) {
                throw new BusinessException(ResultCode.ACTIVITY_EXPIRED.getCode(), "活动未开始或已结束");
            }

            // P2-11: 区间重叠黄金判定定理（Interval Overlap Detection）
            // 校验学生已有报名活动的 [startTime, endTime] 区间，杜绝时间冲突与恶意多头占坑
            if (a.getStartTime() != null && a.getEndTime() != null) {
                List<Activity> enrolledActivities = baseMapper.selectActiveEnrolledActivities(sid, aid);
                if (enrolledActivities != null) {
                    for (Activity other : enrolledActivities) {
                        if (other.getStartTime() != null && other.getEndTime() != null) {
                            boolean overlap = a.getStartTime().isBefore(other.getEndTime()) && a.getEndTime().isAfter(other.getStartTime());
                            if (overlap) {
                                throw new BusinessException(ResultCode.BAD_REQUEST.getCode(),
                                        String.format("报名失败：该活动时间与您已报名的活动【%s】存在时间冲突，不可兼报！", other.getTitle()));
                            }
                        }
                    }
                }
            }

            StudentActivity old = getOne(new LambdaQueryWrapper<StudentActivity>()
                    .eq(StudentActivity::getStudentId, sid)
                    .eq(StudentActivity::getActivityId, aid), false);
            if (old != null && old.getStatus() != StudentActivityStatus.CANCELLED.getCode()) {
                throw new BusinessException(ResultCode.BAD_REQUEST.getCode(), "您已报名该活动");
            }
            ActivityWaitlist waiting = waitlistMapper.selectOne(new LambdaQueryWrapper<ActivityWaitlist>()
                    .eq(ActivityWaitlist::getStudentId, sid)
                    .eq(ActivityWaitlist::getActivityId, aid));
            if (waiting != null && Objects.equals(waiting.getStatus(), ActivityWaitlistStatus.WAITING.getCode())) {
                throw new BusinessException(ResultCode.BAD_REQUEST.getCode(), "您已在候补队列中");
            }

            // P2-4: 若开启候补且已有候补等待者，优先触发递补，杜绝外部直接报名抢占候补名额
            boolean hasWaiting = false;
            if (Objects.equals(a.getWaitlistEnabled(), 1)) {
                Long waitingCount = waitlistMapper.selectCount(new LambdaQueryWrapper<ActivityWaitlist>()
                        .eq(ActivityWaitlist::getActivityId, aid)
                        .eq(ActivityWaitlist::getStatus, ActivityWaitlistStatus.WAITING.getCode())
                        .eq(ActivityWaitlist::getDeleted, 0));
                if (waitingCount != null && waitingCount > 0) {
                    promote(aid);
                    Long remaining = waitlistMapper.selectCount(new LambdaQueryWrapper<ActivityWaitlist>()
                            .eq(ActivityWaitlist::getActivityId, aid)
                            .eq(ActivityWaitlist::getStatus, ActivityWaitlistStatus.WAITING.getCode())
                            .eq(ActivityWaitlist::getDeleted, 0));
                    hasWaiting = remaining != null && remaining > 0;
                }
            }

            ReserveResult reservation;
            if (hasWaiting) {
                Activity latest = activityMapper.selectOne(new LambdaQueryWrapper<Activity>()
                        .eq(Activity::getId, aid)
                        .last("FOR UPDATE"));
                if (latest == null) {
                    latest = activityMapper.selectById(aid);
                }
                Activity act = latest != null ? latest : a;
                if (!isActivityOpenForSignup(act)) {
                    reservation = new ReserveResult(ReserveOutcome.CLOSED, act);
                } else {
                    reservation = new ReserveResult(ReserveOutcome.FULL, act);
                }
            } else {
                reservation = reserveParticipant(a);
            }
            if (reservation.outcome() == ReserveOutcome.SUCCESS) {
                StudentActivity rec = old == null ? new StudentActivity() : old;
                rec.setStudentId(sid);
                rec.setActivityId(aid);
                rec.setSignupTime(LocalDateTime.now());
                rec.setStatusEnum(StudentActivityStatus.REGISTERED);
                rec.setPointsAwarded(0);
                rec.setDeleted(0);
                if (rec.getId() == null) {
                    save(rec);
                } else {
                    updateById(rec);
                }
                refreshActivityCacheAfterCommit(aid);
                return ActivitySignupVO.builder().status("ENROLLED").waitlist(false).message("您已成功正式报名！").build();
            }
            if (reservation.outcome() == ReserveOutcome.CLOSED) {
                // 并发期间活动被结束/归档：不能因为「候补开关还开着」就把学生塞进已结束活动的队列。
                throw new BusinessException(ResultCode.ACTIVITY_EXPIRED.getCode(), "活动未开始或已结束");
            }

            Activity current = reservation.currentActivity();
            if (current == null || !Objects.equals(current.getWaitlistEnabled(), 1)) {
                throw new BusinessException(ResultCode.BAD_REQUEST.getCode(), "活动报名名额已满");
            }

            // 名额已满才会走到这里，且 reserveParticipant 已对 activity 行加了 FOR UPDATE 锁。
            // 「查最大序号 + 插入候补」必须在同一把行锁内完成，否则不同学生并发候补会拿到相同序号
            // （2026-10-31 实测：5 个并发产生 4 条 queue_number=1 的候补记录）。
            int max = Optional.ofNullable(waitlistMapper.selectTailQueueNumberForUpdate(aid)).orElse(0);
            ActivityWaitlist w = waiting == null ? new ActivityWaitlist() : waiting;
            w.setActivityId(aid);
            w.setStudentId(sid);
            w.setQueueNumber(max + 1);
            w.setStatusEnum(ActivityWaitlistStatus.WAITING);
            w.setWaitTime(LocalDateTime.now());
            w.setPromotedTime(null);
            w.setDeleted(0);
            if (w.getId() == null) {
                waitlistMapper.insert(w);
            } else {
                waitlistMapper.updateById(w);
            }

            // 动态计算当前排位。必须用 FOR UPDATE 当前读，否则 REPEATABLE READ 快照会让
            // 并发入队的三个人都看到「第 1 位」，即使数据库里的 queue_number 已经是 1/2/3。
            Long currentRank = waitlistMapper.countActiveAheadForUpdate(aid, w.getQueueNumber());
            int rank = currentRank != null && currentRank > 0 ? currentRank.intValue() : 1;
            refreshActivityCacheAfterCommit(aid);
            return ActivitySignupVO.builder()
                    .status("WAITLIST")
                    .waitlist(true)
                    .queueNumber(rank)
                    .message("名额已满，已进入候补队列（当前排第 " + rank + " 位）")
                    .build();
        }));
    }

    @Override
    public String cancelSignup(Long activityId) {
        Long sid = currentStudentId();
        return withLock("student:signup:" + sid, () -> transactionTemplate.execute(status -> {
            StudentActivity rec = getOne(new LambdaQueryWrapper<StudentActivity>()
                    .eq(StudentActivity::getStudentId, sid)
                    .eq(StudentActivity::getActivityId, activityId)
                    .eq(StudentActivity::getStatus, StudentActivityStatus.REGISTERED.getCode()));
            if (rec != null) {
                // P2-10: 活动取消时效前置守卫，活动已开始或已结束严禁取消报名，杜绝跨时空转正已结束活动
                Activity a = activityMapper.selectById(activityId);
                if (a != null) {
                    LocalDateTime now = LocalDateTime.now();
                    if ((a.getStartTime() != null && now.isAfter(a.getStartTime()))
                            || Objects.equals(a.getStatus(), ActivityStatus.ENDED.getCode())
                            || Objects.equals(a.getStatus(), ActivityStatus.CLOSED.getCode())) {
                        throw new BusinessException(ResultCode.BAD_REQUEST.getCode(), "活动已开始或已结束，无法取消报名");
                    }
                }
                rec.setStatusEnum(StudentActivityStatus.CANCELLED);
                updateById(rec);
                activityMapper.decrementParticipant(activityId);
                promote(activityId);
                refreshActivityCacheAfterCommit(activityId);
                return "已取消报名";
            }
            ActivityWaitlist w = waitlistMapper.selectOne(new LambdaQueryWrapper<ActivityWaitlist>()
                    .eq(ActivityWaitlist::getStudentId, sid)
                    .eq(ActivityWaitlist::getActivityId, activityId)
                    .eq(ActivityWaitlist::getStatus, ActivityWaitlistStatus.WAITING.getCode())
                    .eq(ActivityWaitlist::getDeleted, 0));
            if (w != null) {
                w.setStatusEnum(ActivityWaitlistStatus.CANCELLED);
                int updated = waitlistMapper.updateById(w);
                if (updated > 0) {
                    refreshActivityCacheAfterCommit(activityId);
                    return "已退出候补队列";
                }
                throw new BusinessException(ResultCode.BAD_REQUEST.getCode(), "未找到有效报名记录");
            }
            throw new BusinessException(ResultCode.BAD_REQUEST.getCode(), "未找到有效报名记录");
        }));
    }

    @Override
    public void promoteWaitlist(Long activityId) {
        promote(activityId);
        refreshActivityCacheAfterCommit(activityId);
    }

    private void promote(Long aid) {
        withLock("activity:waitlist:promote:" + aid, () -> {
            while (true) {
                // P1-1: 候补队首查询必须当前读加锁 (FOR UPDATE)，杜绝 RR 快照读重复递补同一人
                ActivityWaitlist w = waitlistMapper.selectOne(new LambdaQueryWrapper<ActivityWaitlist>()
                        .eq(ActivityWaitlist::getActivityId, aid)
                        .eq(ActivityWaitlist::getStatus, ActivityWaitlistStatus.WAITING.getCode())
                        .eq(ActivityWaitlist::getDeleted, 0)
                        .orderByAsc(ActivityWaitlist::getQueueNumber)
                        .last("LIMIT 1 FOR UPDATE"));
                Activity activity = activityMapper.selectById(aid);
                if (w == null || activity == null || !Objects.equals(w.getStatus(), ActivityWaitlistStatus.WAITING.getCode())) {
                    return null;
                }

                // P2-3: 递补时安全获取候选人学生锁，防止与候选人正在进行的报名/取消产生并发冲突与死锁
                RLock studentLock = redissonClient.getLock("student:signup:" + w.getStudentId());
                boolean locked = false;
                try {
                    locked = studentLock.tryLock(500, TimeUnit.MILLISECONDS);
                    if (!locked) {
                        log.warn("候补候选人正处于并发操作中，暂保留候补队首待下次递补: studentId={}, activityId={}", w.getStudentId(), aid);
                        return null;
                    }

                    // P2-11: 候补转正时先做时间冲突校验，冲突者直接取消并递补下一位。
                    // 必须在 reserveParticipant 之前判断：先占名额再发现冲突会把 participant_count
                    // 永久多加 1，且没有任何报名记录来释放它。
                    if (activity.getStartTime() != null && activity.getEndTime() != null) {
                        List<Activity> enrolled = baseMapper.selectActiveEnrolledActivities(w.getStudentId(), aid);
                        boolean hasConflict = false;
                        if (enrolled != null) {
                            for (Activity other : enrolled) {
                                if (other.getStartTime() != null && other.getEndTime() != null) {
                                    if (activity.getStartTime().isBefore(other.getEndTime()) && activity.getEndTime().isAfter(other.getStartTime())) {
                                        hasConflict = true;
                                        break;
                                    }
                                }
                            }
                        }
                        if (hasConflict) {
                            log.info("候补转正检测到时间重叠冲突，自动跳过该候选人并顺延递补: studentId={}, activityId={}", w.getStudentId(), aid);
                            w.setStatusEnum(ActivityWaitlistStatus.CANCELLED);
                            waitlistMapper.updateById(w);
                            continue;
                        }
                    }

                    ReserveResult reservation = reserveParticipant(activity);
                    if (reservation.outcome() != ReserveOutcome.SUCCESS) {
                        // 名额仍被别人抢占或活动已结束：候选人继续留在队首，等下一次释放再递补。
                        log.info("候补转正暂未获得名额，保留队首等待下次递补: studentId={}, activityId={}, outcome={}",
                                w.getStudentId(), aid, reservation.outcome());
                        return null;
                    }

                    // P1-2: 退出候补与取消报名递补并发 CAS 守卫更新，防并发覆盖
                    w.setStatusEnum(ActivityWaitlistStatus.PROMOTED);
                    w.setPromotedTime(LocalDateTime.now());
                    int updated = waitlistMapper.updateById(w);
                    if (updated == 0) {
                        log.warn("候补候选人状态已被并发修改，放弃本次递补并回退名额: studentId={}, waitlistId={}", w.getStudentId(), w.getId());
                        activityMapper.decrementParticipant(aid);
                        continue;
                    }

                    // P1-1: 正式报名记录锁定当前读
                    StudentActivity rec = getOne(new LambdaQueryWrapper<StudentActivity>()
                            .eq(StudentActivity::getStudentId, w.getStudentId())
                            .eq(StudentActivity::getActivityId, aid)
                            .last("LIMIT 1 FOR UPDATE"), false);
                    if (rec == null) {
                        rec = new StudentActivity();
                    }
                    rec.setStudentId(w.getStudentId());
                    rec.setActivityId(aid);
                    rec.setSignupTime(LocalDateTime.now());
                    rec.setStatusEnum(StudentActivityStatus.REGISTERED);
                    rec.setPointsAwarded(0);
                    rec.setDeleted(0);
                    if (rec.getId() == null) {
                        save(rec);
                    } else {
                        updateById(rec);
                    }

                    // P2-10: 候补转正即时触达闭环，事务提交后触发系统通知与 WebSocket 强提醒
                    final Long promotedStudentId = w.getStudentId();
                    final String actTitle = activity.getTitle();
                    com.campus.common.tx.AfterCommitExecutor.run(() -> notifyWaitlistPromoted(promotedStudentId, aid, actTitle));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    log.warn("获取候补学生锁被中断: studentId={}", w.getStudentId(), e);
                    return null;
                } finally {
                    if (locked && studentLock.isHeldByCurrentThread()) {
                        studentLock.unlock();
                    }
                }
            }
        });
    }

    private void notifyWaitlistPromoted(Long studentId, Long activityId, String activityTitle) {
        if (sysNoticeService == null) {
            return;
        }
        try {
            String title = "活动候补转正通知";
            String content = String.format("🎉 恭喜！您候补报名的活动【%s】已成功递补转正为正式报名，请准时参加！", activityTitle);
            sysNoticeService.createAndSendNotice(2, studentId, "waitlist_promoted", title, content, activityId);
        } catch (Exception e) {
            log.error("候补转正系统通知推送异常: studentId={}, activityId={}, error={}", studentId, activityId, e.getMessage());
        }
    }

    @Override
    public ActivityCheckinVO checkin(ActivityCheckinDTO dto) {
        Long sid = currentStudentId();
        Long aid = dto.getActivityId();
        // P1-7: 细化锁粒度至学生打卡维度 student:checkin:{sid}:{aid}，彻底拆解双重嵌套锁与活动级全局串行化阻断
        return withLock("student:checkin:" + sid + ":" + aid, () -> transactionTemplate.execute(status -> {
            CheckinContext context = CheckinContext.builder()
                    .studentId(sid)
                    .dto(dto)
                    .build();

            checkinChainPipeline.execute(context);

            Activity a = context.getActivity();
            StudentActivity rec = context.getStudentActivity();

            int points = a.getPoints() == null ? 0 : a.getPoints();
            LocalDateTime now = LocalDateTime.now();
            rec.setStatusEnum(StudentActivityStatus.COMPLETED);
            rec.setCheckinTime(now);
            rec.setCheckinLatitude(dto.getCheckinLatitude());
            rec.setCheckinLongitude(dto.getCheckinLongitude());
            rec.setQrNonceUsed(dto.getNonce());
            rec.setPointsAwarded(points);
            if (context.getCheckinDistance() != null) {
                rec.setCheckinDistance(context.getCheckinDistance());
            }
            updateById(rec);

            // 签到核验全链路通过后，记录签到码使用记录
            if (context.getCheckinCode() != null) {
                codeMapper.markUsed(context.getCheckinCode().getId(), sid);
            }

            // 统一调用 StudentScoreService 进行积分原子入账、记账流水与 WebSocket 通知
            int currentPoints = studentScoreService.rewardActivityCheckin(sid, rec.getId(), a.getTitle(), points);

            publishAfterCommit(Map.of("studentId", sid, "activityId", aid, "recordId", rec.getId()));
            boolean issued = false;
            if (Objects.equals(a.getCertificateEnabled(), 1)) {
                Certificate c = new Certificate();
                c.setCertificateNo("CERT-" + aid + "-" + sid + "-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase());
                c.setStudentId(sid);
                c.setActivityId(aid);
                c.setTitle(a.getCertificateTitle());
                c.setIssuer(a.getCertificateIssuer());
                c.setIssueTime(now);
                c.setStatusEnum(CertificateStatus.VALID);
                c.setVerifyCount(0);
                c.setDeleted(0);
                certificateService.save(c);
                issued = true;

                if (certificateRenderService != null && c.getId() != null) {
                    final Long certId = c.getId();
                    com.campus.common.tx.AfterCommitExecutor.run(() -> certificateRenderService.renderAndUpload(certId));
                }
            }
            return ActivityCheckinVO.builder()
                    .pointsAwarded(points)
                    .currentPoints(currentPoints)
                    .certificateIssued(issued)
                    .checkinTime(now)
                    .build();
        }));
    }


    @Override
    public IPage<MyActivityVO> myList(Integer page, Integer size, Integer status) {
        Long studentId = currentStudentId();
        long current = Math.max(page == null ? 1 : page, 1);
        long pageSize = Math.min(Math.max(size == null ? 10 : size, 1), 100);
        List<MyActivityVO> records = new ArrayList<>();

        List<StudentActivity> ownRecords = Collections.emptyList();
        if (status == null || status != 4) {
            ownRecords = list(new LambdaQueryWrapper<StudentActivity>()
                    .eq(StudentActivity::getStudentId, studentId)
                    .eq(status != null, StudentActivity::getStatus, status)
                    .orderByDesc(StudentActivity::getSignupTime));
        }

        List<ActivityWaitlist> waitlists = Collections.emptyList();
        if (status == null || status == 4) {
            waitlists = waitlistMapper.selectList(new LambdaQueryWrapper<ActivityWaitlist>()
                    .eq(ActivityWaitlist::getStudentId, studentId)
                    .eq(ActivityWaitlist::getStatus, ActivityWaitlistStatus.WAITING.getCode())
                    .eq(ActivityWaitlist::getDeleted, 0)
                    .orderByDesc(ActivityWaitlist::getWaitTime));
        }

        // 收集活动 ID 批量回表，彻底消除循环内 selectById 的 N+1 查询隐患
        Set<Long> activityIds = new HashSet<>();
        for (StudentActivity r : ownRecords) {
            if (r.getActivityId() != null) activityIds.add(r.getActivityId());
        }
        for (ActivityWaitlist w : waitlists) {
            if (w.getActivityId() != null) activityIds.add(w.getActivityId());
        }

        Map<Long, Activity> activityMap = getActivitiesByIds(activityIds);

        for (StudentActivity record : ownRecords) {
            Activity activity = activityMap.get(record.getActivityId());
            // 活动被物理删除或软删后回表为 null：绝不能组装成「无标题空卡片」。
            // 这类记录是历史脏数据（活动删除时没有级联清理报名表），直接跳过比渲染空卡片安全。
            if (!isActivityVisible(activity)) {
                log.debug("我的活动：跳过无主报名记录 studentActivityId={}, activityId={}",
                        record.getId(), record.getActivityId());
                continue;
            }
            records.add(toMyActivityVO(record, null, activity));
        }
        for (ActivityWaitlist waitlist : waitlists) {
            Activity activity = activityMap.get(waitlist.getActivityId());
            if (isActivityVisible(activity)) {
                records.add(toMyActivityVO(null, waitlist, activity));
            }
        }

        records.sort(Comparator.comparing(this::activityRecordTime, Comparator.nullsLast(Comparator.reverseOrder())));
        long total = records.size();
        int from = (int) Math.min((current - 1) * pageSize, total);
        int to = (int) Math.min((long) from + pageSize, total);
        Page<MyActivityVO> result = new Page<>(current, pageSize, total);
        result.setRecords(records.subList(from, to));
        return result;
    }

    /**
     * 活动是否仍然可见：存在且未被软删。
     *
     * <p>报名表与候补表是历史累积的，活动被删除时不会级联清理子表，
     * 于是「我的活动」回表必然出现 {@code null}。渲染成空标题卡片比直接跳过更糟，
     * 所以报名与候补两条路径共用这一个判定。</p>
     */
    private boolean isActivityVisible(Activity activity) {
        return activity != null && !Objects.equals(activity.getDeleted(), 1);
    }

    private Map<Long, Activity> getActivitiesByIds(Set<Long> activityIds) {
        if (activityIds == null || activityIds.isEmpty()) {
            return Collections.emptyMap();
        }
        try {
            List<Activity> list = activityMapper.selectBatchIds(activityIds);
            if (list != null && !list.isEmpty()) {
                return list.stream().filter(Objects::nonNull)
                        .collect(java.util.stream.Collectors.toMap(Activity::getId, java.util.function.Function.identity(), (a, b) -> a));
            }
        } catch (Exception e) {
            log.warn("批量查询活动详情异常，降级为单条回表: {}", e.getMessage());
        }
        // 兼容单测未 mock selectBatchIds 而是 mock 了 selectById 的场景
        Map<Long, Activity> fallback = new HashMap<>();
        for (Long id : activityIds) {
            Activity a = activityMapper.selectById(id);
            if (a != null) {
                fallback.put(id, a);
            }
        }
        return fallback;
    }

    private LocalDateTime activityRecordTime(MyActivityVO record) {
        return record.getSignupTime() != null ? record.getSignupTime() : record.getCreateTime();
    }

    private MyActivityVO toMyActivityVO(StudentActivity record, ActivityWaitlist waitlist) {
        Long activityId = record != null ? record.getActivityId() : waitlist.getActivityId();
        Activity activity = activityMapper.selectById(activityId);
        return toMyActivityVO(record, waitlist, activity);
    }

    private MyActivityVO toMyActivityVO(StudentActivity record, ActivityWaitlist waitlist, Activity activity) {
        Long activityId = record != null ? record.getActivityId() : waitlist.getActivityId();
        MyActivityVO vo = new MyActivityVO();
        if (record != null) {
            vo.setId(record.getId());
            vo.setStudentId(record.getStudentId());
            vo.setActivityId(record.getActivityId());
            vo.setSignupTime(record.getSignupTime());
            vo.setCheckinTime(record.getCheckinTime());
            vo.setCheckinLatitude(record.getCheckinLatitude());
            vo.setCheckinLongitude(record.getCheckinLongitude());
            vo.setCheckinDistance(record.getCheckinDistance());
            vo.setQrNonceUsed(record.getQrNonceUsed());
            vo.setPointsAwarded(record.getPointsAwarded());
            vo.setStatus(record.getStatus());
            vo.setRemark(record.getRemark());
            vo.setCreateTime(record.getCreateTime());
            vo.setUpdateTime(record.getUpdateTime());
            vo.setDeleted(record.getDeleted());
        } else {
            vo.setId(waitlist.getId());
            vo.setStudentId(waitlist.getStudentId());
            vo.setActivityId(waitlist.getActivityId());
            vo.setSignupTime(waitlist.getWaitTime());
            vo.setCreateTime(waitlist.getCreateTime() != null ? waitlist.getCreateTime() : waitlist.getWaitTime());
            vo.setUpdateTime(waitlist.getUpdateTime());
            vo.setStatus(StudentActivityStatus.WAITLIST.getCode());
            vo.setPointsAwarded(0);
            vo.setDeleted(waitlist.getDeleted());
            // 动态计算当前有效排位顺位
            Long rank = waitlistMapper.selectCount(new LambdaQueryWrapper<ActivityWaitlist>()
                    .eq(ActivityWaitlist::getActivityId, waitlist.getActivityId())
                    .eq(ActivityWaitlist::getStatus, 1)
                    .eq(ActivityWaitlist::getDeleted, 0)
                    .le(ActivityWaitlist::getQueueNumber, waitlist.getQueueNumber()));
            vo.setQueueNumber(rank != null && rank > 0 ? rank.intValue() : 1);
        }
        if (activity != null) {
            vo.setTitle(activity.getTitle());
            vo.setCategory(activity.getCategory());
            vo.setCoverImage(activity.getCoverImage());
            vo.setPoints(activity.getPoints());
            vo.setStartTime(activity.getStartTime());
            vo.setEndTime(activity.getEndTime());
            vo.setLocationName(activity.getLocationName());
            vo.setLocationAddress(activity.getLocationAddress());
            vo.setLongitude(activity.getLongitude());
            vo.setLatitude(activity.getLatitude());
            vo.setLocationRadius(activity.getLocationRadius());
            vo.setLocationCheckEnabled(activity.getLocationCheckEnabled());
            vo.setCertificateEnabled(activity.getCertificateEnabled());
            vo.setCertificateTitle(activity.getCertificateTitle());
        }
        return vo;
    }
    @Override
    public IPage<ActivityRecordVO> adminList(Integer page, Integer size, String studentName, String studentNo, String activityTitle, Integer status) {
        AuthUtil.requireAdminId();
        long current = Math.max(page == null ? 1 : page, 1);
        long pageSize = Math.min(Math.max(size == null ? 10 : size, 1), 100);
        return baseMapper.selectAdminPage(new Page<>(current, pageSize), trim(studentName), trim(studentNo), trim(activityTitle), status);
    }

    @Override
    public ActivityRecordMetricsVO getRecordMetrics() {
        ActivityRecordMetricsVO vo = baseMapper.selectRecordMetrics();
        return vo != null ? vo : ActivityRecordMetricsVO.builder()
                .totalRecords(0L)
                .completedCount(0L)
                .pendingCount(0L)
                .cancelledCount(0L)
                .pointsDistributed(0L)
                .build();
    }

    private Long currentStudentId() {
        return AuthUtil.requireStudentId();
    }

    private String trim(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    /**
     * 尝试占用一个正式名额，并在失败时区分「名额满」与「活动已关闭」。
     *
     * <p>条件自增失败后，用一个 {@code SELECT ... FOR UPDATE} 当前读拿最新活动状态：
     * 一方面避免 REPEATABLE READ 快照误判，另一方面把这行锁保留到事务结束，
     * 让随后「查候补最大序号 + 插入」在并发下串行化，杜绝相同 queue_number。</p>
     */
    private ReserveResult reserveParticipant(Activity activity) {
        if (activity == null || activity.getId() == null) {
            return new ReserveResult(ReserveOutcome.CLOSED, null);
        }
        if (activityMapper.incrementParticipantIfAvailable(activity.getId()) > 0) {
            return new ReserveResult(ReserveOutcome.SUCCESS, null);
        }

        Activity latest = activityMapper.selectOne(new LambdaQueryWrapper<Activity>()
                .eq(Activity::getId, activity.getId())
                .last("FOR UPDATE"));
        if (!isActivityOpenForSignup(latest)) {
            return new ReserveResult(ReserveOutcome.CLOSED, latest);
        }

        // 条件自增失败后可能紧接着发生了取消/管理员扩额，而这个事务刚拿到行锁、看到的是最新值。
        // 此时在锁内再尝试一次条件自增，避免「名额已空却把学生塞进候补，且没人再触发递补」。
        // 这不是旧实现的快照重试：行锁已持有，latest 是当前读，且最多再试一次。
        if (hasAvailableCapacity(latest)
                && activityMapper.incrementParticipantIfAvailable(activity.getId()) > 0) {
            return new ReserveResult(ReserveOutcome.SUCCESS, latest);
        }
        return new ReserveResult(ReserveOutcome.FULL, latest);
    }

    private boolean hasAvailableCapacity(Activity activity) {
        int limit = activity.getRegistrationLimit() == null ? 0 : activity.getRegistrationLimit();
        int used = activity.getParticipantCount() == null ? 0 : activity.getParticipantCount();
        return limit == 0 || used < limit;
    }

    /** 报名窗口：状态未开始/进行中、未删除且尚未到结束时间。 */
    private boolean isActivityOpenForSignup(Activity activity) {
        if (activity == null || Objects.equals(activity.getDeleted(), 1)) {
            return false;
        }
        boolean statusOpen = Objects.equals(activity.getStatus(), ActivityStatus.NOT_STARTED.getCode())
                || Objects.equals(activity.getStatus(), ActivityStatus.IN_PROGRESS.getCode());
        boolean timeOpen = activity.getEndTime() == null || activity.getEndTime().isAfter(LocalDateTime.now());
        return statusOpen && timeOpen;
    }

    private enum ReserveOutcome { SUCCESS, FULL, CLOSED }

    private record ReserveResult(ReserveOutcome outcome, Activity currentActivity) {}

    private void publishAfterCommit(Map<String, Object> message) {
        com.campus.common.tx.AfterCommitExecutor.run(() -> {
            try {
                rabbitTemplate.convertAndSend(RabbitMqConfig.ACTIVITY_EXCHANGE,
                        RabbitMqConfig.ACTIVITY_CHECKIN_ROUTING_KEY, message);
            } catch (Exception e) {
                log.error("Post-commit check-in event publish failed: {}", message, e);
            }
        });
    }

    private void refreshActivityCacheAfterCommit(Long activityId) {
        com.campus.common.tx.AfterCommitExecutor.run(() -> activityCacheService.requestRefresh(activityId));
    }

    private <T> T withLock(String key, java.util.function.Supplier<T> action) {
        RLock lock = redissonClient.getLock(key);
        boolean acquired;
        try {
            // Omitting leaseTime enables Redisson's watchdog auto-renewal.
            acquired = lock.tryLock(LOCK_WAIT_SECONDS, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new BusinessException(ResultCode.ERROR.getCode(), "操作被中断");
        } catch (Exception e) {
            log.error("Redisson lock acquisition failed for key {}", key, e);
            throw new BusinessException(ResultCode.ERROR.getCode(), "系统繁忙，请稍后重试");
        }
        if (!acquired) {
            throw new BusinessException(ResultCode.BAD_REQUEST.getCode(), "操作处理中，请勿重复提交");
        }
        try {
            return action.get();
        }
        finally {
            if (lock.isHeldByCurrentThread()) {
                lock.unlock();
            }
        }
    }
}
