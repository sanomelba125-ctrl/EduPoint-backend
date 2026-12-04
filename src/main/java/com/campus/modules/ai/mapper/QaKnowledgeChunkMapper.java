package com.campus.modules.ai.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.campus.modules.ai.entity.QaKnowledgeChunk;
import com.campus.modules.ai.rag.model.SparseChunkHit;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

import java.util.List;

/**
 * AI 知识库分块与向量索引 Mapper 接口
 */
@Mapper
public interface QaKnowledgeChunkMapper extends BaseMapper<QaKnowledgeChunk> {

    @Select("""
            <script>
            SELECT
                id,
                knowledge_id AS knowledgeId,
                chunk_index AS chunkIndex,
                category,
                title,
                heading,
                content,
                MATCH(title, content) AGAINST(#{query} IN NATURAL LANGUAGE MODE) AS score
            FROM qa_knowledge_chunk
            WHERE status = 1
            <if test="category != null and category != ''">
                AND category = #{category}
            </if>
                AND MATCH(title, content) AGAINST(#{query} IN NATURAL LANGUAGE MODE) &gt; 0
            ORDER BY score DESC
            LIMIT #{limit}
            </script>
            """)
    List<SparseChunkHit> searchFullText(
            @Param("query") String query,
            @Param("category") String category,
            @Param("limit") int limit);
}
