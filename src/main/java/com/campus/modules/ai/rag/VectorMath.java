package com.campus.modules.ai.rag;

import com.alibaba.fastjson2.JSON;
import org.springframework.util.StringUtils;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.List;

/**
 * 向量数学计算、L2 归一化、序列化与内容摘要工具类
 */
public final class VectorMath {

    private VectorMath() {
    }

    /**
     * 对向量执行 L2 归一化（单位向量点积即余弦相似度）
     */
    public static float[] normalize(float[] vector) {
        if (vector == null || vector.length == 0) {
            return new float[0];
        }
        double sumSq = 0.0;
        for (float v : vector) {
            sumSq += (double) v * v;
        }
        if (sumSq <= 1e-12) {
            return vector.clone();
        }
        double norm = Math.sqrt(sumSq);
        float[] normalized = new float[vector.length];
        for (int i = 0; i < vector.length; i++) {
            normalized[i] = (float) (vector[i] / norm);
        }
        return normalized;
    }

    /**
     * 计算两个等长向量的点积
     */
    public static double dotProduct(float[] a, float[] b) {
        if (a == null || b == null || a.length == 0 || a.length != b.length) {
            return 0.0;
        }
        double sum = 0.0;
        for (int i = 0; i < a.length; i++) {
            sum += (double) a[i] * b[i];
        }
        return sum;
    }

    /**
     * 计算任意两个向量的余弦相似度（兼容未归一化向量）
     */
    public static double cosineSimilarity(float[] a, float[] b) {
        if (a == null || b == null || a.length == 0 || a.length != b.length) {
            return 0.0;
        }
        double dot = 0.0;
        double normA = 0.0;
        double normB = 0.0;
        for (int i = 0; i < a.length; i++) {
            dot += (double) a[i] * b[i];
            normA += (double) a[i] * a[i];
            normB += (double) b[i] * b[i];
        }
        if (normA <= 1e-12 || normB <= 1e-12) {
            return 0.0;
        }
        return dot / (Math.sqrt(normA) * Math.sqrt(normB));
    }

    /**
     * 序列化 float 数组为 JSON 字符串
     */
    public static String toJson(float[] vector) {
        if (vector == null || vector.length == 0) {
            return null;
        }
        return JSON.toJSONString(vector);
    }

    /**
     * 从 JSON 字符串反序列化 float 数组，容忍异常数据
     */
    public static float[] fromJson(String json) {
        if (!StringUtils.hasText(json)) {
            return null;
        }
        try {
            List<Double> values = JSON.parseArray(json, Double.class);
            if (values == null || values.isEmpty()) {
                return null;
            }
            float[] result = new float[values.size()];
            for (int i = 0; i < values.size(); i++) {
                Double val = values.get(i);
                result[i] = val != null ? val.floatValue() : 0.0f;
            }
            return result;
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 计算 UTF-8 文本的 SHA-256 十六进制摘要
     */
    public static String sha256Hex(String text) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest((text != null ? text : "").getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                String part = Integer.toHexString(0xff & b);
                if (part.length() == 1) {
                    hex.append('0');
                }
                hex.append(part);
            }
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", e);
        }
    }
}
