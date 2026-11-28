package com.campus.modules.mall;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.campus.common.metrics.CampusMetricsCollector;
import com.campus.modules.mall.entity.Gift;
import com.campus.modules.mall.entity.LocalMessage;
import com.campus.modules.mall.entity.StudentGift;
import com.campus.modules.mall.mapper.GiftMapper;
import com.campus.modules.mall.mapper.LocalMessageMapper;
import com.campus.modules.mall.mapper.StudentGiftMapper;
import com.campus.modules.mall.service.GiftStockRedisService;
import com.campus.modules.mall.service.LocalMessageService;
import com.campus.modules.mall.service.PointLedger;
import com.campus.modules.mall.service.StudentGiftService;
import com.campus.modules.mall.service.impl.StudentGiftServiceImpl;
import com.campus.modules.mall.task.GiftOrderTimeoutScheduler;
import com.campus.modules.mall.task.OutboxRetryScheduler;
import com.campus.modules.student.entity.Student;
import com.campus.modules.student.mapper.StudentMapper;
import com.campus.modules.system.service.SysNoticeService;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.test.util.ReflectionTestUtils;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import org.apache.ibatis.builder.MapperBuilderAssistant;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 礼品订单取消/超时关单与库存补偿专项边界测试
 * 覆盖 4 个核心场景：
 * 1. P1: 订单取消/超时关单可靠持久化 Outbox 补偿消息，Outbox 调度器幂等自愈回补 Redis；
 * 2. P2-1: 超时关单定时任务连续失败订单隔离防头部阻塞；
 * 3. P2-2: 缓存过期/淘汰时秒杀冷启动懒加载库存扣除在途预扣量；
 * 4. P3: 注销/已删除学生取消订单时退分状态正确记录为 0 (未退/不退)。
 */
@ExtendWith(MockitoExtension.class)
class GiftOrderCompensationBoundaryTest {

    @BeforeAll
    static void initMybatisPlusMetadata() {
        MybatisConfiguration configuration = new MybatisConfiguration();
        GlobalConfig globalConfig = new GlobalConfig();
        globalConfig.setDbConfig(new GlobalConfig.DbConfig());
        GlobalConfigUtils.setGlobalConfig(configuration, globalConfig);
        TableInfoHelper.initTableInfo(new MapperBuilderAssistant(configuration, ""), StudentGift.class);
    }

    @Nested
    @DisplayName("P1: Redis 库存回补 Outbox 兜底与自愈")
    class ScenarioP1StockCompensation {

        @Mock
        private LocalMessageMapper localMessageMapper;
        @Mock
        private RabbitTemplate rabbitTemplate;
        @Mock
        private GiftStockRedisService giftStockRedisService;
        @Mock
        private CampusMetricsCollector metricsCollector;
        @Mock
        private StudentGiftService studentGiftService;
        @Mock
        private StudentGiftMapper studentGiftMapper;
        @Mock
        private GiftMapper giftMapper;
        @Mock
        private StudentMapper studentMapper;
        @Mock
        private PointLedger pointLedger;
        @Mock
        private SysNoticeService sysNoticeService;

        private LocalMessageService localMessageService;
        private OutboxRetryScheduler outboxRetryScheduler;
        private StudentGiftServiceImpl studentGiftServiceImpl;

        @BeforeEach
        void setUp() {
            localMessageService = new LocalMessageService(localMessageMapper);
            outboxRetryScheduler = new OutboxRetryScheduler(
                    localMessageService, rabbitTemplate, giftStockRedisService, metricsCollector, studentGiftService);

            studentGiftServiceImpl = new StudentGiftServiceImpl(
                    giftMapper, studentMapper, pointLedger, sysNoticeService, rabbitTemplate,
                    null, null, null, null, metricsCollector, giftStockRedisService, localMessageService, null);
            ReflectionTestUtils.setField(studentGiftServiceImpl, "baseMapper", studentGiftMapper);
        }

        @Test
        @DisplayName("P1: 订单取消时必须在事务内落库 BIZ_STOCK_COMPENSATE 类型的 Outbox 消息")
        void testCancelOrder_ShouldPersistStockCompensateOutboxMessage() {
            Long orderId = 2001L;
            Long studentId = 101L;
            Long giftId = 10L;
            int quantity = 2;

            StudentGift order = new StudentGift();
            order.setId(orderId);
            order.setOrderNo("ORD-P1-001");
            order.setStudentId(studentId);
            order.setGiftId(giftId);
            order.setQuantity(quantity);
            order.setPointsCost(200);
            order.setStatus(1);

            when(studentGiftMapper.selectById(orderId)).thenReturn(order);
            when(studentGiftMapper.cancelOrderWithStatusGuard(eq(orderId), eq(1), eq(1), any(LocalDateTime.class), anyString(), isNull()))
                    .thenReturn(1);
            when(giftMapper.increaseStock(eq(giftId), eq(quantity))).thenReturn(1);

            Student student = new Student();
            student.setId(studentId);
            student.setCurrentPoints(50);
            student.setDeleted(0);
            when(studentMapper.selectById(studentId)).thenReturn(student);

            studentGiftServiceImpl.studentCancelOrder(orderId, studentId);

            ArgumentCaptor<LocalMessage> messageCaptor = ArgumentCaptor.forClass(LocalMessage.class);
            verify(localMessageMapper, times(1)).insert(messageCaptor.capture());

            LocalMessage saved = messageCaptor.getValue();
            assertEquals("cancel:" + orderId, saved.getMessageId());
            assertEquals(OutboxRetryScheduler.BIZ_STOCK_COMPENSATE, saved.getBizType());
            assertEquals(String.valueOf(orderId), saved.getBizId());
            assertEquals(0, saved.getStatus());
            assertTrue(saved.getPayload().contains("\"giftId\":10"));
            assertTrue(saved.getPayload().contains("\"quantity\":2"));
        }

        @Test
        @DisplayName("P1: Outbox 重试任务扫描到 BIZ_STOCK_COMPENSATE 时直接调用 Redis 幂等回补并标记完成")
        void testOutboxScheduler_StockCompensate_Success_ShouldMarkConsumed() {
            String messageId = "cancel:2002";
            LocalMessage message = new LocalMessage();
            message.setMessageId(messageId);
            message.setBizType(OutboxRetryScheduler.BIZ_STOCK_COMPENSATE);
            message.setBizId("2002");
            message.setPayload("{\"giftId\":15,\"quantity\":3}");
            message.setStatus(0);
            message.setRetryCount(0);

            when(localMessageMapper.selectPendingMessages(any(LocalDateTime.class), eq(5), eq(50)))
                    .thenReturn(List.of(message));
            when(giftStockRedisService.compensateStockOnce(eq(15L), eq(3), eq(messageId))).thenReturn(1);

            outboxRetryScheduler.retryPendingMessages();

            verify(giftStockRedisService, times(1)).compensateStockOnce(eq(15L), eq(3), eq(messageId));
            verify(localMessageMapper, times(1)).markAsConsumed(messageId);
            verify(giftStockRedisService, times(1)).evictGiftCacheWithDoubleDelete(15L);
            verifyNoInteractions(rabbitTemplate);
        }

        @Test
        @DisplayName("P1: Redis 回补执行返回 -2 (异常) 时抛异常触发指数退避递增重试")
        void testOutboxScheduler_StockCompensate_Failure_ShouldIncrementRetry() {
            String messageId = "cancel:2003";
            LocalMessage message = new LocalMessage();
            message.setMessageId(messageId);
            message.setBizType(OutboxRetryScheduler.BIZ_STOCK_COMPENSATE);
            message.setBizId("2003");
            message.setPayload("{\"giftId\":15,\"quantity\":1}");
            message.setStatus(0);
            message.setRetryCount(1);

            when(localMessageMapper.selectPendingMessages(any(LocalDateTime.class), eq(5), eq(50)))
                    .thenReturn(List.of(message));
            when(giftStockRedisService.compensateStockOnce(eq(15L), eq(1), eq(messageId))).thenReturn(-2);

            outboxRetryScheduler.retryPendingMessages();

            verify(localMessageMapper, times(1)).incrementRetry(eq(messageId), any(LocalDateTime.class), anyString());
            verify(localMessageMapper, never()).markAsConsumed(anyString());
            verify(metricsCollector, times(1)).recordOutboxRetry();
        }

        @Test
        @DisplayName("P1: BIZ_STOCK_COMPENSATE 达到最大重试次数时判死并标记失败，不误调秒杀下单回补")
        void testOutboxScheduler_StockCompensate_DeadMessage_ShouldMarkFailed() {
            String messageId = "cancel:2004";
            LocalMessage deadMessage = new LocalMessage();
            deadMessage.setMessageId(messageId);
            deadMessage.setBizType(OutboxRetryScheduler.BIZ_STOCK_COMPENSATE);
            deadMessage.setBizId("2004");
            deadMessage.setPayload("{\"giftId\":15,\"quantity\":1}");
            deadMessage.setStatus(0);
            deadMessage.setRetryCount(5);

            when(localMessageMapper.selectPendingMessages(any(LocalDateTime.class), eq(5), eq(50)))
                    .thenReturn(List.of(deadMessage));

            outboxRetryScheduler.retryPendingMessages();

            verify(localMessageMapper, times(1)).markAsFailed(eq(messageId), eq(3), anyString());
            verify(metricsCollector, times(1)).recordOutboxDead();
            verify(studentGiftService, never()).markSeckillFailed(anyLong(), anyString(), anyString());
        }

        @Test
        @DisplayName("P1: 当 LocalMessage 的 retryCount 为 null 时，重试调度安全兜底不抛 NPE")
        void testOutboxScheduler_StockCompensate_NullRetryCount_ShouldIncrementSafely() {
            String messageId = "cancel:2005";
            LocalMessage message = new LocalMessage();
            message.setMessageId(messageId);
            message.setBizType(OutboxRetryScheduler.BIZ_STOCK_COMPENSATE);
            message.setBizId("2005");
            message.setPayload("{\"giftId\":15,\"quantity\":1}");
            message.setStatus(0);
            message.setRetryCount(null); // 模拟历史或异常数据中 retryCount 为 null

            when(localMessageMapper.selectPendingMessages(any(LocalDateTime.class), eq(5), eq(50)))
                    .thenReturn(List.of(message));
            when(giftStockRedisService.compensateStockOnce(eq(15L), eq(1), eq(messageId))).thenReturn(-2);

            assertDoesNotThrow(() -> outboxRetryScheduler.retryPendingMessages());

            verify(localMessageMapper, times(1)).incrementRetry(eq(messageId), any(LocalDateTime.class), anyString());
            verify(metricsCollector, times(1)).recordOutboxRetry();
        }
    }

    @Nested
    @DisplayName("P2-1: 超时关单定时任务连续失败隔离 (防头部阻塞)")
    class ScenarioP2HeadOfLineBlocking {

        @Mock
        private StudentGiftService studentGiftService;

        private GiftOrderTimeoutScheduler scheduler;

        @BeforeEach
        void setUp() {
            scheduler = new GiftOrderTimeoutScheduler(studentGiftService);
            ReflectionTestUtils.setField(scheduler, "orderTimeoutMs", 86_400_000L);
        }

        @Test
        @DisplayName("P2-1: 订单单笔连续关单失败达到 3 次后自动隔离，后续轮次排除该订单防头部阻塞")
        void testHeadOfLineBlocking_ConsecutiveFailures_ShouldIsolateOrder() {
            StudentGift poisonOrder = new StudentGift();
            poisonOrder.setId(9001L);
            poisonOrder.setOrderNo("ORD-POISON-001");

            StudentGift normalOrder = new StudentGift();
            normalOrder.setId(9002L);
            normalOrder.setOrderNo("ORD-NORMAL-002");

            when(studentGiftService.list(any(LambdaQueryWrapper.class)))
                    .thenReturn(List.of(poisonOrder));
            doThrow(new RuntimeException("poison dirty data")).when(studentGiftService).expireOrder(9001L);

            // 前 3 轮执行均失败
            for (int i = 0; i < 3; i++) {
                scheduler.closeExpiredPendingOrders();
            }
            verify(studentGiftService, times(3)).expireOrder(9001L);

            // 第 4 轮：毒订单已被隔离，MySQL 查询 wrapper 带有 notIn(9001L)
            ArgumentCaptor<LambdaQueryWrapper<StudentGift>> captor = ArgumentCaptor.forClass(LambdaQueryWrapper.class);
            when(studentGiftService.list(captor.capture())).thenReturn(List.of(normalOrder));

            scheduler.closeExpiredPendingOrders();

            verify(studentGiftService, times(1)).expireOrder(9002L);
            LambdaQueryWrapper<StudentGift> wrapper = captor.getValue();
            String sqlSegment = wrapper.getSqlSegment();
            assertNotNull(sqlSegment);
            assertTrue(sqlSegment.contains("NOT IN") || sqlSegment.contains("not in"));
        }

        @Test
        @DisplayName("P2-1: 订单关单成功后重置失败计数，不产生隔离")
        void testExpireSuccess_ShouldClearFailCount() {
            StudentGift retryOrder = new StudentGift();
            retryOrder.setId(9003L);
            retryOrder.setOrderNo("ORD-RETRY-003");

            when(studentGiftService.list(any(LambdaQueryWrapper.class)))
                    .thenReturn(List.of(retryOrder));

            // 第一次失败，第二次成功
            doThrow(new RuntimeException("temporary db timeout"))
                    .doNothing()
                    .when(studentGiftService).expireOrder(9003L);

            scheduler.closeExpiredPendingOrders();
            scheduler.closeExpiredPendingOrders();

            verify(studentGiftService, times(2)).expireOrder(9003L);

            // 第三次执行依然正常包含该订单（未被隔离）
            ArgumentCaptor<LambdaQueryWrapper<StudentGift>> captor = ArgumentCaptor.forClass(LambdaQueryWrapper.class);
            when(studentGiftService.list(captor.capture())).thenReturn(List.of());

            scheduler.closeExpiredPendingOrders();
            LambdaQueryWrapper<StudentGift> wrapper = captor.getValue();
            String sqlSegment = wrapper.getSqlSegment();
            assertTrue(sqlSegment == null || !sqlSegment.contains("NOT IN"));
        }

        @Test
        @DisplayName("P2-1: 连续失败订单超过 TTL 过期后，自动从隔离名单移出，允许重新调度")
        void testHeadOfLineBlocking_ExpiredFailures_ShouldNotRemainIsolated() throws Exception {
            StudentGift retryOrder = new StudentGift();
            retryOrder.setId(9004L);
            retryOrder.setOrderNo("ORD-EXPIRE-004");

            when(studentGiftService.list(any(LambdaQueryWrapper.class)))
                    .thenReturn(List.of(retryOrder));
            doThrow(new RuntimeException("temporary db failure")).when(studentGiftService).expireOrder(9004L);

            // 失败 3 次导致隔离
            for (int i = 0; i < 3; i++) {
                scheduler.closeExpiredPendingOrders();
            }

            // 通过反射将该记录的 expireAt 设为过去时间（模拟 1 天后过期）
            Object mapObj = ReflectionTestUtils.getField(scheduler, "localFailCounts");
            assertNotNull(mapObj);
            @SuppressWarnings("unchecked")
            Map<Long, Object> map = (Map<Long, Object>) mapObj;
            Object record = map.get(9004L);
            assertNotNull(record);
            ReflectionTestUtils.setField(record, "expireAt", System.currentTimeMillis() - 1000);

            // 再次执行时，过期失败记录已被清理，不在隔离名单中
            ArgumentCaptor<LambdaQueryWrapper<StudentGift>> captor = ArgumentCaptor.forClass(LambdaQueryWrapper.class);
            when(studentGiftService.list(captor.capture())).thenReturn(List.of());

            scheduler.closeExpiredPendingOrders();

            LambdaQueryWrapper<StudentGift> wrapper = captor.getValue();
            String sqlSegment = wrapper.getSqlSegment();
            assertTrue(sqlSegment == null || !sqlSegment.contains("NOT IN"));
        }
    }

    @Nested
    @DisplayName("P2-2: 缓存过期/淘汰懒加载预热扣除在途预扣量")
    class ScenarioP2LazyWarmupWithInflight {

        @Mock
        private StringRedisTemplate redis;
        @Mock
        private ValueOperations<String, String> valueOperations;
        @Mock
        private GiftMapper giftMapper;
        @Mock
        private LocalMessageService localMessageService;

        private GiftStockRedisService giftStockRedisService;

        @BeforeEach
        void setUp() {
            when(redis.opsForValue()).thenReturn(valueOperations);
            giftStockRedisService = new GiftStockRedisService(redis, giftMapper, localMessageService);
        }

        @Test
        @DisplayName("P2-2: 秒杀冷启动/Key 过期懒加载时，写入 Redis 的初始库存必须为「MySQL实存 − 在途预扣」")
        @SuppressWarnings("unchecked")
        void testLazyWarmup_ShouldDeductInflightOrderQty() {
            Long giftId = 601L;
            Gift gift = new Gift();
            gift.setId(giftId);
            gift.setStock(20); // MySQL 实存 20
            gift.setDeleted(0);
            when(giftMapper.selectById(giftId)).thenReturn(gift);

            // 发件箱在途预扣 6 件
            when(localMessageService.countInflightOrderQtyByGift()).thenReturn(Map.of(giftId, 6));
            when(valueOperations.setIfAbsent(eq("gift:stock:" + giftId), eq("14"))).thenReturn(true);

            // 首次 preDeductStock 返回 -1 (未预热)，重试扣减返回 1 (成功)
            when(redis.execute(any(RedisScript.class), anyList(), any()))
                    .thenReturn(-1L)
                    .thenReturn(1L);

            boolean result = giftStockRedisService.preDeductStock(giftId, 1);
            assertTrue(result);

            // 验证 SETNX 写入的是 20 - 6 = 14，而不是 20
            verify(valueOperations, times(1)).setIfAbsent("gift:stock:" + giftId, "14");
            verify(valueOperations, never()).setIfAbsent("gift:stock:" + giftId, "20");
        }

        @Test
        @DisplayName("P2-2: 在途预扣量大于或等于 MySQL 实存时，初始库存归零预热，避免预热为负数")
        @SuppressWarnings("unchecked")
        void testLazyWarmup_InflightExceedsStock_ShouldWarmupZero() {
            Long giftId = 602L;
            Gift gift = new Gift();
            gift.setId(giftId);
            gift.setStock(3);
            gift.setDeleted(0);
            when(giftMapper.selectById(giftId)).thenReturn(gift);

            when(localMessageService.countInflightOrderQtyByGift()).thenReturn(Map.of(giftId, 5));
            when(valueOperations.setIfAbsent(eq("gift:stock:" + giftId), eq("0"))).thenReturn(true);

            when(redis.execute(any(RedisScript.class), anyList(), any()))
                    .thenReturn(-1L)
                    .thenReturn(0L); // 0件库存预扣失败

            boolean result = giftStockRedisService.preDeductStock(giftId, 1);
            assertFalse(result);

            verify(valueOperations, times(1)).setIfAbsent("gift:stock:" + giftId, "0");
        }

        @Test
        @DisplayName("P2-2: 在途预扣量统计异常时优雅降级为 0，不破坏懒加载预热和预扣链路")
        @SuppressWarnings("unchecked")
        void testLazyWarmup_InflightCountException_ShouldFallbackToZero() {
            Long giftId = 603L;
            Gift gift = new Gift();
            gift.setId(giftId);
            gift.setStock(10);
            gift.setDeleted(0);
            when(giftMapper.selectById(giftId)).thenReturn(gift);

            // 在途统计抛异常
            when(localMessageService.countInflightOrderQtyByGift()).thenThrow(new RuntimeException("db glitch"));
            when(valueOperations.setIfAbsent(eq("gift:stock:" + giftId), eq("10"))).thenReturn(true);

            when(redis.execute(any(RedisScript.class), anyList(), any()))
                    .thenReturn(-1L)
                    .thenReturn(1L);

            boolean result = giftStockRedisService.preDeductStock(giftId, 1);
            assertTrue(result);

            // 验证优雅降级为 0，初始库存取 MySQL 实存 10
            verify(valueOperations, times(1)).setIfAbsent("gift:stock:" + giftId, "10");
        }
    }

    @Nested
    @DisplayName("P3: 注销/已删除学生取消订单 refund_points_status 假成功修复")
    class ScenarioP3RefundPointsStatus {

        @Mock
        private StudentGiftMapper studentGiftMapper;
        @Mock
        private GiftMapper giftMapper;
        @Mock
        private StudentMapper studentMapper;
        @Mock
        private PointLedger pointLedger;
        @Mock
        private SysNoticeService sysNoticeService;
        @Mock
        private RabbitTemplate rabbitTemplate;
        @Mock
        private GiftStockRedisService giftStockRedisService;
        @Mock
        private LocalMessageService localMessageService;

        private StudentGiftServiceImpl studentGiftService;

        @BeforeEach
        void setUp() {
            studentGiftService = new StudentGiftServiceImpl(
                    giftMapper, studentMapper, pointLedger, sysNoticeService, rabbitTemplate,
                    null, null, null, null, null, giftStockRedisService, localMessageService, null);
            ReflectionTestUtils.setField(studentGiftService, "baseMapper", studentGiftMapper);
        }

        @Test
        @DisplayName("P3: 学生不存在时取消订单，前置校验拦截并将 refund_points_status 写入为 0，且不执行退分与台账")
        void testCancelOrder_StudentNotFound_ShouldUpdateRefundStatusToZero() {
            Long orderId = 3001L;
            Long studentId = 9999L; // 不存在的学生
            Long giftId = 50L;

            StudentGift order = new StudentGift();
            order.setId(orderId);
            order.setOrderNo("ORD-P3-001");
            order.setStudentId(studentId);
            order.setGiftId(giftId);
            order.setQuantity(1);
            order.setPointsCost(100);
            order.setStatus(1);

            when(studentGiftMapper.selectById(orderId)).thenReturn(order);
            when(studentMapper.selectById(studentId)).thenReturn(null);
            when(studentGiftMapper.cancelOrderWithStatusGuard(eq(orderId), eq(1), eq(0), any(LocalDateTime.class), anyString(), eq(0L)))
                    .thenReturn(1);
            when(giftMapper.increaseStock(eq(giftId), eq(1))).thenReturn(1);

            studentGiftService.expireOrder(orderId);

            // 验证直接在前置更新中写入 0，绝无先写 1 再二次修改
            verify(studentGiftMapper, times(1)).cancelOrderWithStatusGuard(eq(orderId), eq(1), eq(0), any(), any(), eq(0L));
            verify(studentGiftMapper, never()).updateRefundPointsStatus(anyLong(), anyInt());
            assertEquals(0, order.getRefundPointsStatus());
            // 验证未向学生加积分，未记录退款台账
            verify(studentMapper, never()).addCurrentPoints(anyLong(), anyInt());
            verify(pointLedger, never()).record(anyLong(), anyInt(), anyInt(), anyInt(), anyString(), anyString(), anyLong(), any());
        }

        @Test
        @DisplayName("P3: 学生已被软删除 (deleted = 1) 时取消订单，前置校验拦截并将 refund_points_status 写入为 0")
        void testCancelOrder_StudentDeleted_ShouldUpdateRefundStatusToZero() {
            Long orderId = 3002L;
            Long studentId = 102L;
            Long giftId = 51L;

            StudentGift order = new StudentGift();
            order.setId(orderId);
            order.setOrderNo("ORD-P3-002");
            order.setStudentId(studentId);
            order.setGiftId(giftId);
            order.setQuantity(1);
            order.setPointsCost(50);
            order.setStatus(1);

            Student deletedStudent = new Student();
            deletedStudent.setId(studentId);
            deletedStudent.setDeleted(1);

            when(studentGiftMapper.selectById(orderId)).thenReturn(order);
            when(studentMapper.selectById(studentId)).thenReturn(deletedStudent);
            when(studentGiftMapper.cancelOrderWithStatusGuard(eq(orderId), eq(1), eq(0), any(LocalDateTime.class), anyString(), eq(0L)))
                    .thenReturn(1);
            when(giftMapper.increaseStock(eq(giftId), eq(1))).thenReturn(1);

            studentGiftService.expireOrder(orderId);

            verify(studentGiftMapper, times(1)).cancelOrderWithStatusGuard(eq(orderId), eq(1), eq(0), any(), any(), eq(0L));
            verify(studentGiftMapper, never()).updateRefundPointsStatus(anyLong(), anyInt());
            assertEquals(0, order.getRefundPointsStatus());
            verify(studentMapper, never()).addCurrentPoints(anyLong(), anyInt());
            verify(pointLedger, never()).record(anyLong(), anyInt(), anyInt(), anyInt(), anyString(), anyString(), anyLong(), any());
        }

        @Test
        @DisplayName("P3: 正常有效学生取消订单，退分正常执行且保持 refund_points_status = 1")
        void testCancelOrder_StudentActive_ShouldRefundAndKeepStatusOne() {
            Long orderId = 3003L;
            Long studentId = 103L;
            Long giftId = 52L;

            StudentGift order = new StudentGift();
            order.setId(orderId);
            order.setOrderNo("ORD-P3-003");
            order.setStudentId(studentId);
            order.setGiftId(giftId);
            order.setQuantity(1);
            order.setPointsCost(50);
            order.setStatus(1);

            Student activeStudent = new Student();
            activeStudent.setId(studentId);
            activeStudent.setCurrentPoints(100);
            activeStudent.setDeleted(0);

            when(studentGiftMapper.selectById(orderId)).thenReturn(order);
            when(studentMapper.selectById(studentId)).thenReturn(activeStudent);
            when(studentGiftMapper.cancelOrderWithStatusGuard(eq(orderId), eq(1), eq(1), any(LocalDateTime.class), anyString(), eq(0L)))
                    .thenReturn(1);
            when(giftMapper.increaseStock(eq(giftId), eq(1))).thenReturn(1);
            when(studentMapper.selectCurrentPoints(studentId)).thenReturn(150);

            studentGiftService.expireOrder(orderId);

            verify(studentGiftMapper, times(1)).cancelOrderWithStatusGuard(eq(orderId), eq(1), eq(1), any(), any(), eq(0L));
            verify(studentGiftMapper, never()).updateRefundPointsStatus(anyLong(), anyInt());
            assertEquals(1, order.getRefundPointsStatus());
            verify(studentMapper, times(1)).addCurrentPoints(studentId, 50);
            verify(pointLedger, times(1)).record(eq(studentId), anyInt(), eq(50), eq(150), anyString(), anyString(), eq(orderId), eq(0L));
        }
    }
}
