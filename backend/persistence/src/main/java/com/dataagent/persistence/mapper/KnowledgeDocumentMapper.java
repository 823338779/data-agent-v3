package com.dataagent.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.dataagent.model.knowledge.KnowledgeBaseDocumentCountRow;
import com.dataagent.persistence.entity.KnowledgeDocumentEntity;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface KnowledgeDocumentMapper extends BaseMapper<KnowledgeDocumentEntity> {

    @Select("SELECT id, user_id, knowledge_base_id, title, content_hash, index_status, chunk_count, "
            + "index_error, indexed_at, created_at, updated_at, is_deleted, deleted_at "
            + "FROM knowledge_documents WHERE user_id = #{userId} AND knowledge_base_id = #{knowledgeBaseId} "
            + "AND is_deleted = false ORDER BY updated_at DESC")
    List<KnowledgeDocumentEntity> listSummariesByKnowledgeBase(
            @Param("userId") UUID userId,
            @Param("knowledgeBaseId") UUID knowledgeBaseId);

    @Select("SELECT * FROM knowledge_documents WHERE id = #{id} AND knowledge_base_id = #{knowledgeBaseId} "
            + "AND user_id = #{userId} AND is_deleted = false")
    KnowledgeDocumentEntity findByIdAndUser(
            @Param("id") UUID id,
            @Param("knowledgeBaseId") UUID knowledgeBaseId,
            @Param("userId") UUID userId);

    @Select({
        "<script>",
        "SELECT knowledge_base_id, COUNT(1) AS doc_count FROM knowledge_documents",
        "WHERE user_id = #{userId} AND is_deleted = false AND knowledge_base_id IN",
        "<foreach collection='kbIds' item='kbId' open='(' separator=',' close=')'>#{kbId}</foreach>",
        "GROUP BY knowledge_base_id",
        "</script>"
    })
    List<KnowledgeBaseDocumentCountRow> countByKnowledgeBaseIds(
            @Param("userId") UUID userId,
            @Param("kbIds") Collection<UUID> kbIds);

    @Select({
        "<script>",
        "SELECT id FROM knowledge_documents",
        "WHERE user_id = #{userId} AND is_deleted = false AND id IN",
        "<foreach collection='docIds' item='docId' open='(' separator=',' close=')'>#{docId}</foreach>",
        "</script>"
    })
    List<UUID> findActiveIds(
            @Param("userId") UUID userId,
            @Param("docIds") Collection<UUID> docIds);

    @Update("UPDATE knowledge_documents SET title = #{title}, content = #{content}, content_hash = #{contentHash}, "
            + "index_status = #{indexStatus}, chunk_count = #{chunkCount}, index_error = #{indexError} "
            + "WHERE id = #{id} AND knowledge_base_id = #{knowledgeBaseId} AND user_id = #{userId} AND is_deleted = false")
    int updateContentAndStatus(
            @Param("id") UUID id,
            @Param("knowledgeBaseId") UUID knowledgeBaseId,
            @Param("userId") UUID userId,
            @Param("title") String title,
            @Param("content") String content,
            @Param("contentHash") String contentHash,
            @Param("indexStatus") String indexStatus,
            @Param("chunkCount") int chunkCount,
            @Param("indexError") String indexError);

    @Update("UPDATE knowledge_documents SET index_status = #{indexStatus}, chunk_count = #{chunkCount}, "
            + "index_error = #{indexError}, indexed_at = #{indexedAt} "
            + "WHERE id = #{id} AND user_id = #{userId} AND is_deleted = false")
    int updateIndexState(
            @Param("id") UUID id,
            @Param("userId") UUID userId,
            @Param("indexStatus") String indexStatus,
            @Param("chunkCount") int chunkCount,
            @Param("indexError") String indexError,
            @Param("indexedAt") Instant indexedAt);

    @Update("UPDATE knowledge_documents SET is_deleted = true, deleted_at = CURRENT_TIMESTAMP "
            + "WHERE id = #{id} AND knowledge_base_id = #{knowledgeBaseId} AND user_id = #{userId} AND is_deleted = false")
    int softDeleteOwned(
            @Param("id") UUID id,
            @Param("knowledgeBaseId") UUID knowledgeBaseId,
            @Param("userId") UUID userId);

    @Update("UPDATE knowledge_documents SET is_deleted = true, deleted_at = CURRENT_TIMESTAMP "
            + "WHERE knowledge_base_id = #{knowledgeBaseId} AND user_id = #{userId} AND is_deleted = false")
    int softDeleteByKnowledgeBase(
            @Param("knowledgeBaseId") UUID knowledgeBaseId,
            @Param("userId") UUID userId);
}
