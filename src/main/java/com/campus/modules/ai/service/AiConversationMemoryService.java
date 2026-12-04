package com.campus.modules.ai.service;

/**
 * AI 多轮对话记忆领域服务接口（Redis 滑动窗口 + 溢出异步摘要压缩）
 */
public interface AiConversationMemoryService {

    /**
     * 加载多轮上下文（优先命中 Redis；冷启动回源数据库并自动去重当前提问、过滤私域敏感明细）
     */
    ConversationMemoryContext loadContext(Long studentId, String conversationId, String currentUserQuestion);

    /**
     * 追加一轮有效对话，达到阈值时触发滑动窗口截断与异步摘要压缩
     */
    void appendTurn(Long studentId, String conversationId, String userContent, String assistantContent);

    /**
     * 清空指定会话或学生的记忆缓存
     */
    void clearMemory(Long studentId, String conversationId);
}
