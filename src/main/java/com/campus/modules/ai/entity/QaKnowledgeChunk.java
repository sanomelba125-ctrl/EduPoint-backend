package com.campus.modules.ai.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;

/**
 * AI 知识库分块与向量索引实体
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@TableName("qa_knowledge_chunk")
public class QaKnowledgeChunk {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** 关联 qa_knowledge.id */
    private Long knowledgeId;

    /** 分块序号(从0开始) */
    private Integer chunkIndex;

    /** 知识分类 */
    private String category;

    /** 所属知识问题标题 */
    private String title;

    /** 所属 Markdown 小节标题 */
    private String heading;

    /** 分块文本内容 */
    private String content;

    /** 内容 SHA-256 摘要 */
    private String contentHash;

    /** 向量模型名称 */
    private String embeddingModel;

    /** 向量维度 */
    private Integer embeddingDim;

    /** L2 归一化后的 float 向量 JSON 数组 */
    private String embeddingJson;

    /** 状态: 1-启用 0-停用 */
    private Integer status;

    /** 创建时间 */
    private LocalDateTime createTime;

    /** 更新时间 */
    private LocalDateTime updateTime;
}
