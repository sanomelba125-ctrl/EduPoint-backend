package com.campus.modules.activity.service.impl;

import com.baomidou.mybatisplus.extension.service.impl.ServiceImpl;
import com.baomidou.mybatisplus.core.metadata.IPage;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.campus.common.auth.AuthUtil;
import com.campus.common.exception.BusinessException;
import com.campus.common.result.ResultCode;
import com.campus.config.ActivityQrCodeProperties;
import com.campus.modules.activity.dto.ActivityPageQuery;
import com.campus.modules.activity.dto.ActivitySaveDTO;
import com.campus.modules.activity.dto.QrCodeVO;
import com.campus.modules.activity.entity.ActivityWaitlist;
import com.campus.modules.activity.entity.Activity;
import com.campus.modules.activity.entity.ActivityCheckinCode;
import com.campus.modules.activity.enums.ActivityCheckinCodeStatus;
import com.campus.modules.activity.enums.ActivityStatus;
import com.campus.modules.activity.mapper.ActivityMapper;
import com.campus.modules.activity.mapper.ActivityWaitlistMapper;
import com.campus.modules.activity.mapper.StudentActivityMapper;
import com.campus.modules.activity.entity.StudentActivity;
import com.campus.modules.activity.service.ActivityCheckinCodeService;
import com.campus.modules.activity.service.ActivityCacheService;
import com.campus.modules.activity.service.ActivityService;
import com.campus.modules.activity.service.StudentActivityService;
import com.campus.common.util.QrCodeUtil;
import jakarta.annotation.Resource;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.math.BigDecimal;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.Objects;
import java.util.UUID;

/**
 * Activity 服务实现类
 * 负责具体业务逻辑实现
 */
@Service
public class ActivityServiceImpl extends ServiceImpl<ActivityMapper, Activity> implements ActivityService {

    private static final DateTimeFormatter DATETIME_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    @Resource
    private ActivityCheckinCodeService checkinCodeService;

    @Resource
    private ActivityQrCodeProperties qrCodeProperties;

    @Resource
    private ActivityCacheService activityCacheService;

    @Resource
    private StudentActivityMapper studentActivityMapper;

    @Resource
    private ActivityWaitlistMapper activityWaitlistMapper;

    @Resource
    @org.springframework.context.annotation.Lazy
    private StudentActivityService studentActivityService;

    @Override
    public Activity create(ActivitySaveDTO dto) {
        Long adminId = requireAdminId();
        validateTime(dto);
        validateLocation(dto);
        Activity activity = new Activity();
        copy(dto, activity);
        activity.setParticipantCount(0);
        activity.setStatusEnum(resolveStatus(dto.getStartTime(), dto.getEndTime()));
        activity.setCreatedBy(adminId);
        activity.setUpdatedBy(adminId);
        activity.setDeleted(0);
        save(activity);
        activityCacheService.evict(activity.getId());
        return activity;
    }

    @Override
    public Activity update(ActivitySaveDTO dto) {
        Long adminId = requireAdminId();
        if (dto.getId() == null) {
            throw new BusinessException(ResultCode.BAD_REQUEST.getCode(), "活动ID不能为空");
        }
        validateTime(dto);
        validateLocation(dto);
        Activity activity = getById(dto.getId());
        if (activity == null || Objects.equals(activity.getDeleted(), 1)) {
            throw new BusinessException(ResultCode.NOT_FOUND.getCode(), "活动不存在");
        }
        Integer oldLimit = activity.getRegistrationLimit();
        copy(dto, activity);
        if (!Objects.equals(activity.getStatus(), com.campus.modules.activity.enums.ActivityStatus.CLOSED.getCode())) {
            activity.setStatusEnum(resolveStatus(dto.getStartTime(), dto.getEndTime()));
        }
        activity.setUpdatedBy(adminId);
        updateById(activity);
        activityCacheService.evict(activity.getId());

        // P2-4: 管理员活动扩容后，若开启了候补队列且有新扩容名额，自动触发候补转正递补
        Integer newLimit = activity.getRegistrationLimit();
        Integer currentCount = activity.getParticipantCount() == null ? 0 : activity.getParticipantCount();
        boolean capacityAvailable = (newLimit == null || newLimit == 0)
                || (oldLimit != null && oldLimit > 0 && newLimit > oldLimit)
                || (newLimit > currentCount);
        boolean isOpen = Objects.equals(activity.getStatus(), ActivityStatus.NOT_STARTED.getCode())
                || Objects.equals(activity.getStatus(), ActivityStatus.IN_PROGRESS.getCode());
        if (capacityAvailable && isOpen && Objects.equals(activity.getWaitlistEnabled(), 1)) {
            if (studentActivityService != null) {
                studentActivityService.promoteWaitlist(activity.getId());
            }
        }
        return activity;
    }

    @Override
    public void archive(Long id) {
        Long adminId = requireAdminId();
        Activity activity = getById(id);
        if (activity == null || Objects.equals(activity.getDeleted(), 1)) {
            throw new BusinessException(ResultCode.NOT_FOUND.getCode(), "活动不存在");
        }
        activity.setStatusEnum(com.campus.modules.activity.enums.ActivityStatus.CLOSED);
        activity.setUpdatedBy(adminId);
        updateById(activity);
        activityCacheService.evict(activity.getId());
    }

    @Override
    public Activity detail(Long id) {
        Activity activity = activityCacheService.getDetail(id);
        if (activity == null || Objects.equals(activity.getDeleted(), 1)) {
            throw new BusinessException(ResultCode.NOT_FOUND.getCode(), "活动不存在");
        }
        applyStudentStatus(activity);
        return activity;
    }

    @Override
    public IPage<Activity> page(ActivityPageQuery query) {
        long current = Math.max(query.getPage(), 1);
        long size = Math.min(Math.max(query.getSize(), 1), 100);
        String keyword = query.getKeyword();
        boolean hasKeyword = keyword != null && !keyword.isBlank();
        IPage<Activity> result = lambdaQuery()
                .like(hasKeyword, Activity::getTitle, hasKeyword ? keyword.trim() : null)
                .eq(query.getCategory() != null && !query.getCategory().isBlank(), Activity::getCategory, query.getCategory())
                .eq(query.getStatus() != null, Activity::getStatus, query.getStatus())
                .ne(Boolean.TRUE.equals(query.getExcludeArchived()), Activity::getStatus, 3)
                .orderByDesc(Activity::getStartTime)
                .page(new Page<>(current, size));
        applyStudentStatusBatch(result.getRecords());
        return result;
    }

    /** 将当前学生的正式报名/完成/候补状态注入现有活动响应（单条） */
    private void applyStudentStatus(Activity activity) {
        if (activity != null) {
            applyStudentStatusBatch(java.util.Collections.singletonList(activity));
        }
    }

    /** 批量将当前学生的正式报名/完成/候补状态注入活动响应，消除循环内 N+1 查询 */
    private void applyStudentStatusBatch(java.util.List<Activity> activities) {
        if (activities == null || activities.isEmpty()) {
            return;
        }
        for (Activity activity : activities) {
            if (activity != null) {
                activity.setMyEnrollmentStatus("NONE");
                activity.setMyQueueNumber(null);
            }
        }
        if (!isStudentLogin()) {
            return;
        }

        Long studentId = currentStudentId();
        java.util.List<Long> activityIds = activities.stream()
                .filter(Objects::nonNull)
                .map(Activity::getId)
                .filter(Objects::nonNull)
                .collect(java.util.stream.Collectors.toList());
        if (activityIds.isEmpty()) {
            return;
        }

        java.util.List<StudentActivity> records = studentActivityMapper.selectList(
                new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<StudentActivity>()
                        .eq(StudentActivity::getStudentId, studentId)
                        .in(StudentActivity::getActivityId, activityIds)
                        .in(StudentActivity::getStatus, java.util.Arrays.asList(1, 2))
                        .orderByDesc(StudentActivity::getStatus)
        );
        java.util.Map<Long, StudentActivity> enrolledMap = new java.util.HashMap<>();
        for (StudentActivity record : records) {
            enrolledMap.putIfAbsent(record.getActivityId(), record);
        }

        java.util.List<Long> remainingIds = activityIds.stream()
                .filter(id -> !enrolledMap.containsKey(id))
                .collect(java.util.stream.Collectors.toList());

        java.util.Map<Long, ActivityWaitlist> waitlistMap = new java.util.HashMap<>();
        if (!remainingIds.isEmpty()) {
            java.util.List<ActivityWaitlist> waitlists = activityWaitlistMapper.selectList(
                    new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<ActivityWaitlist>()
                            .eq(ActivityWaitlist::getStudentId, studentId)
                            .in(ActivityWaitlist::getActivityId, remainingIds)
                            .eq(ActivityWaitlist::getStatus, 1)
                            .eq(ActivityWaitlist::getDeleted, 0)
                            .orderByAsc(ActivityWaitlist::getQueueNumber)
            );
            for (ActivityWaitlist w : waitlists) {
                waitlistMap.putIfAbsent(w.getActivityId(), w);
            }
        }

        for (Activity activity : activities) {
            if (activity == null || activity.getId() == null) {
                continue;
            }
            StudentActivity record = enrolledMap.get(activity.getId());
            if (record != null) {
                activity.setMyEnrollmentStatus(record.getStatus() != null && record.getStatus() == com.campus.modules.activity.enums.StudentActivityStatus.COMPLETED.getCode() ? "COMPLETED" : "ENROLLED");
                continue;
            }
            ActivityWaitlist waitlist = waitlistMap.get(activity.getId());
            if (waitlist != null) {
                activity.setMyEnrollmentStatus("WAITLIST");
                // 动态计算当前实际有效排位顺位
                Long rank = activityWaitlistMapper.selectCount(new com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper<ActivityWaitlist>()
                        .eq(ActivityWaitlist::getActivityId, activity.getId())
                        .eq(ActivityWaitlist::getStatus, com.campus.modules.activity.enums.ActivityWaitlistStatus.WAITING.getCode())
                        .eq(ActivityWaitlist::getDeleted, 0)
                        .le(ActivityWaitlist::getQueueNumber, waitlist.getQueueNumber()));
                activity.setMyQueueNumber(rank != null && rank > 0 ? rank.intValue() : 1);
            }
        }
    }

    private boolean isStudentLogin() {
        return AuthUtil.isStudent();
    }

    private Long currentStudentId() {
        return AuthUtil.requireStudentId();
    }

    @Override
    @Transactional(rollbackFor = Exception.class)
    public QrCodeVO generateQrCode(Long activityId) {
        // 1. 鉴权：必须是已登录的管理员
        requireAdminId();

        // 2. 校验活动是否存在
        Activity activity = getById(activityId);
        if (activity == null || Objects.equals(activity.getDeleted(), 1)) {
            throw new BusinessException(ResultCode.NOT_FOUND.getCode(), "活动不存在");
        }
        if (Objects.equals(activity.getStatus(), com.campus.modules.activity.enums.ActivityStatus.ENDED.getCode())
                || Objects.equals(activity.getStatus(), com.campus.modules.activity.enums.ActivityStatus.CLOSED.getCode())) {
            throw new BusinessException(ResultCode.ACTIVITY_EXPIRED.getCode(), "已结束或已归档的活动不能生成签到码");
        }

        // 3. 失效该活动的所有当前有效码（status=0 → 2）
        checkinCodeService.invalidateActiveCodes(activityId);

        // 4. 生成新的 nonce（UUID去横线，大写）
        String nonce = "NONCE_" + UUID.randomUUID().toString().replace("-", "").substring(0, 14).toUpperCase();

        // 5. 生成 HMAC-SHA256 签名：sign = HmacSHA256(activityId + ":" + nonce, SIGN_SECRET)
        String sign = hmacSha256(activityId + ":" + nonce, qrCodeProperties.getSignSecret());
        String signToken = "SIGN_" + sign.toUpperCase();

        // 6. 计算过期时间
        int validSeconds = qrCodeProperties.getValidSeconds();
        LocalDateTime expireTime = LocalDateTime.now().plusSeconds(validSeconds);

        // 7. 持久化到 activity_checkin_code 表
        ActivityCheckinCode code = new ActivityCheckinCode();
        code.setActivityId(activityId);
        code.setNonce(nonce);
        code.setSign(signToken);
        code.setExpireTime(expireTime);
        code.setStatus(ActivityCheckinCodeStatus.UNUSED.getCode());
        checkinCodeService.save(code);

        // 8. 拼装扫码跳转 URL
        String qrContent = qrCodeProperties.getCheckinBaseUrl()
                + "?actId=" + activityId
                + "&nonce=" + nonce
                + "&sign=" + signToken;

        // 9. 使用 ZXing 生成 Base64 Data URL 图片供大屏直显
        String qrCodeBase64 = QrCodeUtil.generateQrCodeBase64(qrContent, 300, 300);

        return QrCodeVO.builder()
                .activityId(activityId)
                .nonce(nonce)
                .sign(signToken)
                .expireTime(expireTime.format(DATETIME_FMT))
                .validSeconds(validSeconds)
                .qrContent(qrContent)
                .qrCodeBase64(qrCodeBase64)
                .build();
    }

    // ────────── 内部工具方法 ──────────

    /**
     * HMAC-SHA256 签名并返回 Base64-URL 编码（去除 = 填充）
     */
    private String hmacSha256(String data, String secret) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] raw = mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        } catch (Exception e) {
            throw new BusinessException(ResultCode.ERROR.getCode(), "签名生成失败：" + e.getMessage());
        }
    }

    private Long requireAdminId() {
        return AuthUtil.requireAdminId();
    }

    private void validateTime(ActivitySaveDTO dto) {
        if (dto.getEndTime().isBefore(dto.getStartTime())) {
            throw new BusinessException(ResultCode.BAD_REQUEST.getCode(), "活动结束时间不能早于开始时间");
        }
    }

    private void validateLocation(ActivitySaveDTO dto) {
        boolean enabled = Objects.equals(dto.getLocationCheckEnabled(), 1);
        boolean hasCoordinates = dto.getLongitude() != null && dto.getLatitude() != null;
        if (enabled && !hasCoordinates) {
            throw new BusinessException(ResultCode.BAD_REQUEST.getCode(), "开启定位核验时必须配置活动坐标");
        }
        if (enabled) {
            Integer radius = dto.getLocationRadius() == null ? 300 : dto.getLocationRadius();
            if (radius < 50) {
                throw new BusinessException(ResultCode.BAD_REQUEST.getCode(), "定位核验半径不能小于50米");
            }
        }
        if (hasCoordinates && (dto.getLongitude().compareTo(BigDecimal.valueOf(-180)) < 0
                || dto.getLongitude().compareTo(BigDecimal.valueOf(180)) > 0
                || dto.getLatitude().compareTo(BigDecimal.valueOf(-90)) < 0
                || dto.getLatitude().compareTo(BigDecimal.valueOf(90)) > 0)) {
            throw new BusinessException(ResultCode.BAD_REQUEST.getCode(), "活动坐标超出有效范围");
        }
    }

    private com.campus.modules.activity.enums.ActivityStatus resolveStatus(LocalDateTime start, LocalDateTime end) {
        LocalDateTime now = LocalDateTime.now();
        if (now.isBefore(start)) return com.campus.modules.activity.enums.ActivityStatus.NOT_STARTED;
        if (now.isAfter(end)) return com.campus.modules.activity.enums.ActivityStatus.ENDED;
        return com.campus.modules.activity.enums.ActivityStatus.IN_PROGRESS;
    }

    private void copy(ActivitySaveDTO dto, Activity activity) {
        activity.setTitle(dto.getTitle().trim());
        activity.setCategory(dto.getCategory() == null || dto.getCategory().isBlank() ? "OTHER" : dto.getCategory());
        activity.setDescription(dto.getDescription());
        activity.setRuleDescription(dto.getRuleDescription());
        activity.setCoverImage(dto.getCoverImage());
        activity.setPoints(dto.getPoints());
        activity.setStartTime(dto.getStartTime());
        activity.setEndTime(dto.getEndTime());
        activity.setRegistrationLimit(dto.getRegistrationLimit());
        activity.setWaitlistEnabled(dto.getWaitlistEnabled() == null ? 1 : dto.getWaitlistEnabled());
        activity.setLocationName(dto.getLocationName());
        activity.setLocationAddress(dto.getLocationAddress());
        activity.setLongitude(dto.getLongitude());
        activity.setLatitude(dto.getLatitude());
        activity.setLocationRadius(dto.getLocationRadius() == null ? 300 : dto.getLocationRadius());
        activity.setLocationCheckEnabled(dto.getLocationCheckEnabled() == null ? 0 : dto.getLocationCheckEnabled());
        activity.setCertificateEnabled(dto.getCertificateEnabled() == null ? 0 : dto.getCertificateEnabled());
        activity.setCertificateTitle(dto.getCertificateTitle());
        activity.setCertificateIssuer(dto.getCertificateIssuer());
    }
}
