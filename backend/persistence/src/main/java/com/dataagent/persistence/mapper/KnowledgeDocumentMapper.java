package com.dataagent.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.dataagent.model.knowledge.KnowledgeBaseDocumentCountRow;
import com.dataagent.model.knowledge.KnowledgeDocumentVersion;
import com.dataagent.model.knowledge.KnowledgeSyncTarget;
import com.dataagent.persistence.entity.KnowledgeDocumentEntity;
import com.dataagent.persistence.entity.KnowledgeDocumentSourceEntity;
import java.time.Instant;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.apache.ibatis.annotations.Delete;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

@Mapper
public interface KnowledgeDocumentMapper extends BaseMapper<KnowledgeDocumentEntity> {

    String DOCUMENTS = """
            FROM knowledge_documents d LEFT JOIN knowledge_document_sources s
              ON s.document_id = d.id AND s.knowledge_base_id = d.knowledge_base_id
            WHERE d.user_id = #{userId} AND d.knowledge_base_id = #{knowledgeBaseId} AND NOT d.is_deleted
            """;

    @Select("""
            SELECT d.id, d.user_id, d.knowledge_base_id, d.title, d.content_hash, d.index_status, d.chunk_count,
                   d.index_error, d.indexed_at, d.created_at, d.updated_at, d.is_deleted, d.deleted_at,
                   s.source_type, s.source_url, s.read_error
            """ + DOCUMENTS + " ORDER BY d.updated_at DESC")
    List<KnowledgeDocumentEntity> listSummariesByKnowledgeBase(
            @Param("userId") UUID userId,
            @Param("knowledgeBaseId") UUID knowledgeBaseId);

    @Select("SELECT d.*, s.source_type, s.source_url, s.read_error " + DOCUMENTS + " AND d.id = #{id}")
    KnowledgeDocumentEntity findByIdAndUser(
            @Param("id") UUID id,
            @Param("knowledgeBaseId") UUID knowledgeBaseId,
            @Param("userId") UUID userId);

    @Insert("""
            INSERT INTO knowledge_document_sources(document_id, knowledge_base_id, source_type, external_id, source_url)
            VALUES (#{documentId}, #{knowledgeBaseId}, #{sourceType}, #{externalId}, #{sourceUrl})
            """)
    void insertSource(KnowledgeDocumentSourceEntity source);

    String ACTIVE_SOURCES = """
            FROM knowledge_document_sources s
            JOIN knowledge_documents d ON d.id = s.document_id AND d.knowledge_base_id = s.knowledge_base_id
            JOIN knowledge_bases b ON b.id = d.knowledge_base_id AND b.user_id = d.user_id
            JOIN user_account u ON u.user_id = d.user_id
            WHERE NOT d.is_deleted AND NOT b.is_deleted AND NOT u.is_deleted AND s.source_type = 'FEISHU'
            """;

    @Select("SELECT d.user_id, s.knowledge_base_id, s.document_id " + ACTIVE_SOURCES + " ORDER BY s.document_id")
    List<KnowledgeSyncTarget> listSyncTargets();

    @Select("<script>SELECT s.document_id, s.knowledge_base_id, s.source_type, s.external_id, s.source_url, s.read_error "
            + ACTIVE_SOURCES + """
            AND d.user_id = #{target.userId} AND s.knowledge_base_id = #{target.knowledgeBaseId}
            AND s.document_id = #{target.documentId}
            FOR UPDATE OF s <if test="nowait">NOWAIT</if>
            </script>
            """)
    KnowledgeDocumentSourceEntity lockSource(@Param("target") KnowledgeSyncTarget target, @Param("nowait") boolean nowait);

    @Update("""
            UPDATE knowledge_document_sources s SET read_error = #{error}
            FROM knowledge_documents d WHERE d.user_id = #{target.userId} AND NOT d.is_deleted
            AND s.document_id = d.id AND s.document_id = #{target.documentId}
            AND s.knowledge_base_id = #{target.knowledgeBaseId}
            """)
    void updateReadError(@Param("target") KnowledgeSyncTarget target, @Param("error") String error);

    @Delete("""
            <script>
            DELETE FROM knowledge_document_sources s USING knowledge_documents d
            WHERE s.document_id = d.id AND d.user_id = #{userId} AND d.knowledge_base_id = #{kbId}
            <if test="docId != null"> AND d.id = #{docId}</if>
            </script>
            """)
    void deleteSources(@Param("userId") UUID userId, @Param("kbId") UUID kbId, @Param("docId") UUID docId);

    @Select("""
            <script>
            SELECT d.id AS document_id, d.knowledge_base_id, d.content_hash
            FROM knowledge_documents d
            JOIN knowledge_bases b ON b.id = d.knowledge_base_id AND b.user_id = d.user_id
            WHERE d.user_id = #{userId} AND NOT d.is_deleted AND NOT b.is_deleted
              AND d.index_status = 'INDEXED'
              AND d.id IN
              <foreach collection="ids" item="id" open="(" separator="," close=")">#{id}</foreach>
            </script>
            """)
    Set<KnowledgeDocumentVersion> findSearchableVersions(@Param("userId") UUID userId,
            @Param("ids") Collection<UUID> ids);

    // 用 MyBatis 动态 SQL 批量统计多个知识库的文档数。
    @Select({
        // 启用动态标签，让 foreach 能按传入的 ID 数量生成查询条件。
        "<script>",
        // 每条文档记录计为一篇，索引状态和分块数量不影响计数。
        "SELECT knowledge_base_id, COUNT(1) AS doc_count FROM knowledge_documents",
        // 只统计当前账号在指定知识库中未删除的文档。
        "WHERE user_id = #{userId} AND is_deleted = false AND knowledge_base_id IN",
        // 为每个知识库 ID 绑定一个参数，组成 IN 后的括号列表。
        "<foreach collection='kbIds' item='kbId' open='(' separator=',' close=')'>#{kbId}</foreach>",
        // 按知识库分别计数，没有匹配文档的知识库不会产生结果行。
        "GROUP BY knowledge_base_id",
        "</script>"
    })
    // 将每组的知识库 ID 和文档数映射为一条统计记录。
    List<KnowledgeBaseDocumentCountRow> countByKnowledgeBaseIds(
            // 绑定文档所属账号，限定统计范围。
            @Param("userId") UUID userId,
            // 绑定待统计的知识库 ID 集合，供 foreach 遍历。
            @Param("kbIds") Collection<UUID> kbIds);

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
