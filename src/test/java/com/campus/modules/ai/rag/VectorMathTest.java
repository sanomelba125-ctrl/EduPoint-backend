package com.campus.modules.ai.rag;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("Day 2: VectorMath 向量归一化、相似度与 JSON 序列化测试")
class VectorMathTest {

    @Test
    @DisplayName("L2 归一化后点积等于余弦相似度")
    void testNormalizeAndSimilarity() {
        float[] a = VectorMath.normalize(new float[]{3.0f, 4.0f});
        float[] b = VectorMath.normalize(new float[]{6.0f, 8.0f});
        float[] ortho = VectorMath.normalize(new float[]{-4.0f, 3.0f});

        assertEquals(1.0, VectorMath.dotProduct(a, a), 1e-5);
        assertEquals(1.0, VectorMath.dotProduct(a, b), 1e-5);
        assertEquals(0.0, VectorMath.dotProduct(a, ortho), 1e-5);
        assertEquals(VectorMath.dotProduct(a, b), VectorMath.cosineSimilarity(a, b), 1e-5);
    }

    @Test
    @DisplayName("零向量、空向量与 JSON 往返容错")
    void testZeroVectorAndJsonRoundTrip() {
        float[] zero = VectorMath.normalize(new float[]{0.0f, 0.0f});
        assertEquals(0.0, VectorMath.cosineSimilarity(zero, new float[]{1.0f, 0.0f}), 1e-6);
        assertEquals(0.0, VectorMath.dotProduct(new float[]{1.0f}, new float[]{1.0f, 2.0f}), 1e-6);

        float[] raw = new float[]{0.125f, -0.5f, 0.75f};
        String json = VectorMath.toJson(raw);
        float[] parsed = VectorMath.fromJson(json);
        assertNotNull(parsed);
        assertArrayEquals(raw, parsed, 1e-6f);

        assertNull(VectorMath.fromJson("invalid-json"));
        assertNull(VectorMath.fromJson(" "));
    }
}
