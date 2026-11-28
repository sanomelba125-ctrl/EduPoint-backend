package com.campus.modules.mall.task;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.campus.modules.mall.entity.StudentGift;
import com.campus.modules.mall.enums.OrderStatus;
import com.campus.modules.mall.service.StudentGiftService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 超时未提货订单的兜底关单任务。
 *
 * <p><b>为什么需要它：</b>正常关单依赖「延时队列 + 死信」：下单时投一条 TTL 24 小时的消息，
 * 到期后转死信队列触发 {@code expireOrder}。但这条链路上任何一环失效都会让订单永久停在
 * 「待提货」—— 消息投递失败、Broker 重启丢消息、队列被误删、消费端长期停机。
 * 结果是学生积分长期被占用、库存长期被占着不放，而且没有任何告警。
 *
 * <p>本任务以 MySQL 为唯一事实来源，定时扫描「创建时间超过关单时效 + 容差」仍为待提货的订单，
 * 直接走与死信消费完全相同的 {@code expireOrder} 路径（状态守卫 + 退分 + 回补库存），
 * 因此两者并发时也只会有一方生效，天然幂等。
 *
 * <p>容差 5 分钟：避免与 MQ 主链路在同一时刻抢同一批订单，让正常链路先跑完。
 *
 * <p><b>防头部阻塞 (P2-1)：</b>连续失败超限（>= 3 次）的异常订单会被自动隔离并跳过，
 * 绝不允许脏数据订单长期卡在队列头部导致后续所有超时订单全部得不到处理。</p>
 */
@Slf4j
@Component
@ConditionalOnProperty(name = "campus.schedule.enabled", havingValue = "true", matchIfMissing = true)
public class GiftOrderTimeoutScheduler {

    /** 与 MQ 主链路的错峰容差：主链路优先，本任务只在明显超期后介入。 */
    private static final Duration TOLERANCE = Duration.ofMinutes(5);

    /** 单轮处理上限，避免一次拉起过多订单把数据库与事务日志打满。 */
    private static final int BATCH_LIMIT = 100;

    /** 连续关单失败上限：达到该阈值后将该单隔离，避免头部阻塞 (P2-1)。 */
    public static final int MAX_ORDER_EXPIRE_FAILS = 3;
    public static final String KEY_PREFIX_EXPIRE_FAIL = "gift:expire:fail:";
    public static final String KEY_EXPIRE_ISOLATED = "gift:expire:isolated";

    private final StudentGiftService studentGiftService;
    private final StringRedisTemplate redis;
    private final Map<Long, LocalFailRecord> localFailCounts = new ConcurrentHashMap<>();

    private static class LocalFailRecord {
        final AtomicInteger count = new AtomicInteger(0);
        volatile long expireAt = System.currentTimeMillis() + Duration.ofDays(1).toMillis();

        int increment() {
            expireAt = System.currentTimeMillis() + Duration.ofDays(1).toMillis();
            return count.incrementAndGet();
        }

        boolean isExpired() {
            return System.currentTimeMillis() > expireAt;
        }
    }

    public GiftOrderTimeoutScheduler(StudentGiftService studentGiftService) {
        this(studentGiftService, null);
    }

    @Autowired
    public GiftOrderTimeoutScheduler(StudentGiftService studentGiftService,
                                     @Autowired(required = false) StringRedisTemplate redis) {
        this.studentGiftService = studentGiftService;
        this.redis = redis;
    }

    /** 关单时效，与延时队列 TTL 同源配置，避免两边口径不一致。 */
    @Value("${campus.mall.order-timeout-ms:86400000}")
    private long orderTimeoutMs;

    @Scheduled(fixedDelay = 600_000, initialDelay = 60_000)
    public void closeExpiredPendingOrders() {
        LocalDateTime deadline = LocalDateTime.now()
                .minus(Duration.ofMillis(orderTimeoutMs))
                .minus(TOLERANCE);

        List<Long> isolatedIds = getIsolatedOrderIds();

        List<StudentGift> expiredOrders;
        try {
            LambdaQueryWrapper<StudentGift> wrapper = new LambdaQueryWrapper<StudentGift>()
                    .eq(StudentGift::getStatus, OrderStatus.PENDING.getCode())
                    .and(w -> w.isNull(StudentGift::getDeleted).or().eq(StudentGift::getDeleted, 0))
                    .le(StudentGift::getCreateTime, deadline);

            if (isolatedIds != null && !isolatedIds.isEmpty()) {
                // 限制 NOT IN 传入数量最多为 BATCH_LIMIT（100），足够跳过头部连续失败订单，同时防止 SQL 超长或导致全表扫描
                List<Long> notInIds = isolatedIds.size() > BATCH_LIMIT
                        ? isolatedIds.subList(0, BATCH_LIMIT)
                        : isolatedIds;
                wrapper.notIn(StudentGift::getId, notInIds);
            }

            wrapper.orderByAsc(StudentGift::getCreateTime)
                    .last("LIMIT " + BATCH_LIMIT);

            expiredOrders = studentGiftService.list(wrapper);
        } catch (Exception e) {
            log.warn("[超时兜底关单] 扫描超时订单失败，等待下一轮: {}", e.getMessage());
            return;
        }

        if (expiredOrders == null || expiredOrders.isEmpty()) {
            return;
        }

        log.warn("[超时兜底关单] 扫描到 {} 笔超过 {} 小时仍未提货的订单，开始兜底关单（正常链路应已处理，出现即说明 MQ 延时消息可能丢失）",
                expiredOrders.size(), orderTimeoutMs / 3_600_000L);

        int closed = 0;
        int failed = 0;
        for (StudentGift order : expiredOrders) {
            if (isOrderIsolated(order.getId())) {
                log.warn("[超时兜底关单] 订单已在隔离名单中，跳过避免头部阻塞: orderId={}, orderNo={}",
                        order.getId(), order.getOrderNo());
                continue;
            }
            try {
                studentGiftService.expireOrder(order.getId());
                recordOrderExpireSuccess(order.getId());
                closed++;
            } catch (Exception e) {
                failed++;
                recordOrderExpireFailure(order);
                log.error("[超时兜底关单] 单笔关单失败，不影响其余订单: orderId={}, orderNo={}, err={}",
                        order.getId(), order.getOrderNo(), e.getMessage());
            }
        }
        log.warn("[超时兜底关单] 本轮处理结束: 尝试 {} 笔，成功 {} 笔，异常 {} 笔", expiredOrders.size(), closed, failed);
    }

    /**
     * 获取已被隔离的失败订单 ID 列表，用于从扫库中剔除 (P2-1)。
     */
    private List<Long> getIsolatedOrderIds() {
        Set<Long> isolated = new HashSet<>();
        if (redis != null) {
            try {
                Set<String> members = redis.opsForSet().members(KEY_EXPIRE_ISOLATED);
                if (members != null && !members.isEmpty()) {
                    List<String> toPrune = new ArrayList<>();
                    for (String m : members) {
                        try {
                            Long id = Long.valueOf(m);
                            String failKey = KEY_PREFIX_EXPIRE_FAIL + id;
                            Boolean exists = redis.hasKey(failKey);
                            if (Boolean.FALSE.equals(exists)) {
                                toPrune.add(m);
                            } else {
                                isolated.add(id);
                            }
                        } catch (NumberFormatException ignored) {}
                    }
                    if (!toPrune.isEmpty()) {
                        redis.opsForSet().remove(KEY_EXPIRE_ISOLATED, toPrune.toArray());
                        log.info("[超时兜底关单] 已自动驱逐 {} 个过期的隔离订单", toPrune.size());
                    }
                }
            } catch (Exception e) {
                log.warn("[超时兜底关单] 读取/清理 Redis 隔离集合异常: {}", e.getMessage());
            }
        }
        localFailCounts.entrySet().removeIf(entry -> entry.getValue().isExpired());
        for (Map.Entry<Long, LocalFailRecord> entry : localFailCounts.entrySet()) {
            if (entry.getValue().count.get() >= MAX_ORDER_EXPIRE_FAILS) {
                isolated.add(entry.getKey());
            }
        }
        return new ArrayList<>(isolated);
    }

    /**
     * 判断单笔订单是否已被隔离。
     */
    private boolean isOrderIsolated(Long orderId) {
        if (orderId == null) {
            return false;
        }
        LocalFailRecord localCount = localFailCounts.get(orderId);
        if (localCount != null && !localCount.isExpired() && localCount.count.get() >= MAX_ORDER_EXPIRE_FAILS) {
            return true;
        }
        if (redis != null) {
            try {
                Boolean isMember = redis.opsForSet().isMember(KEY_EXPIRE_ISOLATED, String.valueOf(orderId));
                if (Boolean.TRUE.equals(isMember)) {
                    String failKey = KEY_PREFIX_EXPIRE_FAIL + orderId;
                    Boolean exists = redis.hasKey(failKey);
                    if (Boolean.FALSE.equals(exists)) {
                        redis.opsForSet().remove(KEY_EXPIRE_ISOLATED, String.valueOf(orderId));
                        return false;
                    }
                    return true;
                }
            } catch (Exception e) {
                log.warn("[超时兜底关单] 查询 Redis 隔离状态异常: orderId={}, err={}", orderId, e.getMessage());
            }
        }
        return false;
    }

    /**
     * 关单成功后重置失败计数并解除隔离。
     */
    private void recordOrderExpireSuccess(Long orderId) {
        localFailCounts.remove(orderId);
        if (redis != null) {
            try {
                redis.delete(KEY_PREFIX_EXPIRE_FAIL + orderId);
                redis.opsForSet().remove(KEY_EXPIRE_ISOLATED, String.valueOf(orderId));
            } catch (Exception e) {
                log.warn("[超时兜底关单] 清理 Redis 关单失败记录异常: orderId={}, err={}", orderId, e.getMessage());
            }
        }
    }

    /**
     * 关单失败时累计计数，超限时加入隔离集合并打出告警日志。
     */
    private void recordOrderExpireFailure(StudentGift order) {
        long currentFails = localFailCounts.computeIfAbsent(order.getId(), k -> new LocalFailRecord())
                .increment();

        if (redis != null) {
            try {
                String failKey = KEY_PREFIX_EXPIRE_FAIL + order.getId();
                Long redisFails = redis.opsForValue().increment(failKey);
                redis.expire(failKey, Duration.ofDays(1));
                if (redisFails != null) {
                    currentFails = redisFails;
                }
            } catch (Exception e) {
                log.warn("[超时兜底关单] 累加 Redis 关单失败计数异常: orderId={}, err={}", order.getId(), e.getMessage());
            }
        }

        if (currentFails >= MAX_ORDER_EXPIRE_FAILS) {
            if (redis != null) {
                try {
                    redis.opsForSet().add(KEY_EXPIRE_ISOLATED, String.valueOf(order.getId()));
                    redis.expire(KEY_EXPIRE_ISOLATED, Duration.ofDays(7));
                } catch (Exception e) {
                    log.warn("[超时兜底关单] 写入 Redis 隔离集合异常: orderId={}, err={}", order.getId(), e.getMessage());
                }
            }
            log.error("[超时兜底关单/告警] 订单连续超时关单失败达到上限({}): orderId={}, orderNo={}, 已隔离跳过避免头部阻塞",
                    currentFails, order.getId(), order.getOrderNo());
        }
    }
}
