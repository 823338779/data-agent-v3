package com.dataagent.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.dataagent.model.knowledge.KnowledgeBaseDocumentCountRow;
import com.dataagent.model.knowledge.KnowledgeDocumentVersion;
import com.dataagent.model.knowledge.KnowledgeSyncTarget;
import com.dataagent.persistence.entity.KnowledgeDocumentEntity;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;

@Mapper
public interface KnowledgeDocumentMapper extends BaseMapper<KnowledgeDocumentEntity> {

    String ACTIVE_FEISHU_DOCUMENTS = """
            FROM knowledge_documents d
            JOIN knowledge_bases b ON b.id = d.knowledge_base_id AND b.user_id = d.user_id
            JOIN user_account u ON u.user_id = d.user_id
            WHERE NOT d.is_deleted AND NOT b.is_deleted AND NOT u.is_deleted AND d.source_type = 'FEISHU'
            """;

    @Select("SELECT d.user_id, d.knowledge_base_id, d.id AS document_id " + ACTIVE_FEISHU_DOCUMENTS + " ORDER BY d.id")
    List<KnowledgeSyncTarget> listSyncTargets();

    @Select("<script>SELECT d.* " + ACTIVE_FEISHU_DOCUMENTS + """
            AND d.user_id = #{target.userId} AND d.knowledge_base_id = #{target.knowledgeBaseId}
            AND d.id = #{target.documentId}
            FOR UPDATE OF d <if test="nowait">NOWAIT</if>
            </script>
            """)
    KnowledgeDocumentEntity lockFeishuDocument(@Param("target") KnowledgeSyncTarget target, @Param("nowait") boolean nowait);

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
}
