package com.campus.modules.ai.agent.tool;

import com.alibaba.fastjson2.JSONArray;
import com.alibaba.fastjson2.JSONObject;
import com.campus.modules.ai.action.AiPendingActionService;
import com.campus.modules.ai.action.PendingActionPayload;
import com.campus.modules.ai.action.PendingActionType;
import com.campus.modules.mall.entity.Gift;
import com.campus.modules.mall.mapper.GiftMapper;
import com.campus.modules.student.entity.Student;
import com.campus.modules.student.mapper.StudentMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 公开动作预检工具：预检积分商城礼品兑换资格并生成 HITL 待确认卡片（严格不向外部模型返回学生姓名/学号/手机/精确积分余额）
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PrepareGiftExchangeTool implements AiTool {

    private final GiftMapper giftMapper;
    private final StudentMapper studentMapper;
    private final AiPendingActionService pendingActionService;

    @Override
    public String getName() {
        return AiToolEnum.PREPARE_GIFT_EXCHANGE.getFunctionName();
    }

    @Override
    public String getDescription() {
        return AiToolEnum.PREPARE_GIFT_EXCHANGE.getDescription();
    }

    @Override
    public JSONObject getToolDefinition() {
        JSONObject function = new JSONObject();
        function.put("name", getName());
        function.put("description", getDescription());

        JSONObject parameters = new JSONObject();
        parameters.put("type", "object");

        JSONObject properties = new JSONObject();

        JSONObject giftIdProp = new JSONObject();
        giftIdProp.put("type", "integer");
        giftIdProp.put("description", "礼品ID(可先查search_mall_gifts)");
        properties.put("giftId", giftIdProp);

        JSONObject quantityProp = new JSONObject();
        quantityProp.put("type", "integer");
        quantityProp.put("description", "数量(1-5,默认1)");
        quantityProp.put("default", 1);
        properties.put("quantity", quantityProp);

        parameters.put("properties", properties);

        JSONArray required = new JSONArray();
        required.add("giftId");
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
            return AiToolResults.error("请先登录学生账号后再发起礼品兑换");
        }
        Long giftId = arguments != null ? arguments.getLong("giftId") : null;
        if (giftId == null || giftId <= 0) {
            return AiToolResults.error("请先提供明确的礼品 ID（可先检索积分商城礼品列表）");
        }
        int quantity = 1;
        if (arguments != null && arguments.getInteger("quantity") != null) {
            quantity = arguments.getInteger("quantity");
        }
        if (quantity < 1 || quantity > 5) {
            return AiToolResults.error("单次兑换数量必须在 1 至 5 件之间");
        }

        try {
            Gift gift = giftMapper.selectById(giftId);
            if (gift == null || Integer.valueOf(1).equals(gift.getDeleted())) {
                return AiToolResults.error("目标礼品不存在或已删除");
            }
            if (!Integer.valueOf(1).equals(gift.getStatus())) {
                return AiToolResults.error("该礼品已下架，暂不可兑换");
            }
            int stock = gift.getStock() != null ? gift.getStock() : 0;
            if (stock < quantity) {
                return AiToolResults.error(stock <= 0 ? "该礼品库存已被抢光" : "该礼品库存不足，当前仅剩 " + stock + " 件");
            }

            Student student = studentMapper.selectById(studentId);
            if (student == null || Integer.valueOf(1).equals(student.getDeleted())) {
                return AiToolResults.error("未找到当前学生账户档案");
            }
            if (Integer.valueOf(0).equals(student.getStatus())) {
                return AiToolResults.error("当前学生账号已被停用，暂不可兑换礼品");
            }

            int unitPoints = gift.getPointsRequired() != null ? gift.getPointsRequired() : 0;
            int totalCost = unitPoints * quantity;
            int currentPoints = student.getCurrentPoints() != null ? student.getCurrentPoints() : 0;
            if (currentPoints < totalCost) {
                return AiToolResults.error("当前账户可用积分不足，本次兑换共需 " + totalCost + " 积分");
            }

            Map<String, Object> details = new LinkedHashMap<>();
            details.put("giftId", giftId);
            details.put("quantity", quantity);
            details.put("unitPoints", unitPoints);
            details.put("totalPointsCost", totalCost);
            details.put("remainingStock", stock);

            String summary = String.format("兑换「%s」x%d 件（单价 %d 积分，共消耗 %d 积分）",
                    gift.getName(), quantity, unitPoints, totalCost);

            PendingActionPayload pending = pendingActionService.createAction(
                    studentId,
                    PendingActionType.GIFT_EXCHANGE,
                    giftId,
                    gift.getName(),
                    quantity,
                    -totalCost,
                    summary,
                    details
            );

            long expiresInSeconds = Math.max(1L, (pending.expiresAtEpochMs() - System.currentTimeMillis()) / 1000L);
            JSONObject result = new JSONObject();
            result.put("requiresConfirmation", true);
            result.put("actionToken", pending.actionToken());
            result.put("actionType", PendingActionType.GIFT_EXCHANGE.name());
            result.put("expiresInSeconds", expiresInSeconds);
            result.put("targetId", giftId);
            result.put("targetTitle", gift.getName());
            result.put("summary", summary);
            result.put("quantity", quantity);
            result.put("unitPoints", unitPoints);
            result.put("totalPointsCost", totalCost);
            result.put("pointsSufficient", true);
            result.put("details", details);
            return AiToolResults.ok(result);
        } catch (Exception e) {
            log.error("执行 PrepareGiftExchangeTool 异常: giftId={}", giftId, e);
            return AiToolResults.error("礼品兑换预检失败: " + e.getMessage());
        }
    }
}
