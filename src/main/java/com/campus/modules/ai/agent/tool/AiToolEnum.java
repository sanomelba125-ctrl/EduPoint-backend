package com.campus.modules.ai.agent.tool;

import lombok.Getter;
import lombok.RequiredArgsConstructor;

/**
 * AI Function Calling 智能工具枚举定义
 * 对应《智能交互与凭证中心实施规划》5 大只读核心工具
 */
@Getter
@RequiredArgsConstructor
public enum AiToolEnum {

    // 公开工具 (可通过 Tool Calling 发送给外部大模型)
    SEARCH_KNOWLEDGE("search_platform_knowledge", "检索官方规则、打卡、积分与评奖知识库", true),
    SEARCH_OPEN_ACTIVITIES("search_open_activities", "检索当前可报名或进行中的公开活动", true),
    SEARCH_MALL_GIFTS("search_mall_gifts", "检索商城在架且有库存的公开礼品", true),
    PREPARE_ACTIVITY_SIGNUP("prepare_activity_signup", "预检活动报名并生成待确认卡片(不直接落库)", true),
    PREPARE_GIFT_EXCHANGE("prepare_gift_exchange", "预检礼品兑换并生成待确认卡片(不直接下单)", true),

    // 个人工具 (仅限本地模板执行，不发送给外部大模型)
    QUERY_POINTS("query_my_points", "查询当前登录学生本人的实时可用积分余额、累计总积分及最新收支流水记录", false),
    QUERY_ORDERS("query_my_orders", "查询当前登录学生本人的商城礼品兑换订单列表与提货核销码状态", false),
    QUERY_ACTIVITIES("query_my_activities", "查询学生本人已报名、已打卡或正在候补排队的校园活动列表", false),
    QUERY_CERTIFICATES("query_my_certificates", "查询学生本人获得的荣誉结项证书及唯一防伪核验编号", false);

    private final String functionName;
    private final String description;
    private final boolean isPublic;
}
