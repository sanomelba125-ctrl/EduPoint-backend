package com.campus.modules.ai.rag.model;

import lombok.Data;

/**
 * MySQL ngram 全文检索稀疏召回命中记录
 */
@Data
public class SparseChunkHit {

    private Long id;
    private Long knowledgeId;
    private Integer chunkIndex;
    private String category;
    private String title;
    private String heading;
    private String content;
    private Double score;
}
