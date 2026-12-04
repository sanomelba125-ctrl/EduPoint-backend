-- ===================================================================
-- V1.0.13: 创建 AI 知识库分块与向量索引表 (qa_knowledge_chunk)
-- 支持 Hybrid RAG（MySQL ngram 全文检索 + 向量余弦相似度召回 + Rerank 精排）
-- ===================================================================

SET NAMES utf8mb4;
SET FOREIGN_KEY_CHECKS = 0;

CREATE TABLE IF NOT EXISTS `qa_knowledge_chunk` (
    `id` BIGINT NOT NULL AUTO_INCREMENT COMMENT '分块主键ID',
    `knowledge_id` BIGINT NOT NULL COMMENT '关联 qa_knowledge.id',
    `chunk_index` INT NOT NULL DEFAULT 0 COMMENT '分块序号(从0开始)',
    `category` VARCHAR(50) NOT NULL DEFAULT 'RULE' COMMENT '知识分类',
    `title` VARCHAR(255) NOT NULL COMMENT '所属知识问题标题',
    `heading` VARCHAR(255) DEFAULT NULL COMMENT '所属Markdown小节标题',
    `content` TEXT NOT NULL COMMENT '分块文本内容',
    `content_hash` VARCHAR(64) NOT NULL COMMENT '内容SHA-256摘要',
    `embedding_model` VARCHAR(100) DEFAULT NULL COMMENT '向量模型名称',
    `embedding_dim` INT DEFAULT NULL COMMENT '向量维度',
    `embedding_json` MEDIUMTEXT DEFAULT NULL COMMENT 'L2归一化后的float向量JSON数组',
    `status` TINYINT NOT NULL DEFAULT 1 COMMENT '1-启用 0-停用',
    `create_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
    `update_time` DATETIME NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
    PRIMARY KEY (`id`),
    UNIQUE KEY `uk_knowledge_chunk` (`knowledge_id`, `chunk_index`),
    KEY `idx_category_status` (`category`, `status`),
    FULLTEXT KEY `idx_ft_title_content` (`title`, `content`) WITH PARSER ngram
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='AI知识库分块与向量索引表';
