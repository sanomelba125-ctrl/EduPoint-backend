package com.campus.modules.ai.rag;

import com.campus.modules.ai.rag.model.TextChunk;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("Day 2: DocumentChunker 文档切片与摘要测试")
class DocumentChunkerTest {

    private final DocumentChunker chunker = new DocumentChunker();

    @Test
    @DisplayName("Markdown 标题感知分块并保留小节 heading")
    void testMarkdownHeadingSplit() {
        String md = """
                ## 打卡基本要求
                活动现场需要开启手机 GPS 定位权限并扫码签到。
                ### 异常申诉
                若遇网络波动无法扫码，请在活动结束前联系现场工作人员登记补签。
                """;

        List<TextChunk> chunks = chunker.chunk("活动打卡规则", md, "打卡,定位", 400, 60);
        assertEquals(2, chunks.size());
        assertEquals("打卡基本要求", chunks.get(0).heading());
        assertEquals(0, chunks.get(0).chunkIndex());
        assertEquals("异常申诉", chunks.get(1).heading());
        assertEquals(1, chunks.get(1).chunkIndex());
        assertNotEquals(chunks.get(0).contentHash(), chunks.get(1).contentHash());
    }

    @Test
    @DisplayName("超长段落按中文标点递归切分并保留滑动重叠")
    void testRecursiveSplitWithOverlap() {
        String longText = "第一条规则：报名后需按时到场打卡，不可无故缺席。"
                + "第二条规则：如果活动名额已满，可以进入候补队列等待递补。"
                + "第三条规则：每次打卡成功后积分实时到账，可在积分流水查看明细。"
                + "第四条规则：累积积分可在商城兑换文创礼品与专属权益。";

        List<TextChunk> chunks = chunker.chunk("积分与打卡", longText, "积分,候补", 85, 20);
        assertTrue(chunks.size() >= 2, "超长文本应拆分为多个切片");
        for (TextChunk c : chunks) {
            assertTrue(c.content().length() <= 110);
            assertFalse(c.contentHash().isBlank());
        }
    }

    @Test
    @DisplayName("相同内容生成稳定 SHA-256，变更关键词或正文后摘要变化")
    void testContentHashStabilityAndChangeDetection() {
        List<TextChunk> first = chunker.chunk("提货码", "凭提货码前往学工服务台核销。", "提货码", 400, 60);
        List<TextChunk> same = chunker.chunk("提货码", "凭提货码前往学工服务台核销。", "提货码", 400, 60);
        List<TextChunk> changed = chunker.chunk("提货码", "凭提货码前往学工服务台核销。", "提货码,核销", 400, 60);

        assertEquals(1, first.size());
        assertEquals(first.get(0).contentHash(), same.get(0).contentHash());
        assertNotEquals(first.get(0).contentHash(), changed.get(0).contentHash());
        assertTrue(chunker.chunk("空内容", "   ", "", 400, 60).isEmpty());
    }
}
