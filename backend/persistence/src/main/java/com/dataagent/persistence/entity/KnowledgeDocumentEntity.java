package com.dataagent.persistence.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.dataagent.persistence.UuidTypeHandler;
import java.time.Instant;
import java.util.UUID;
import lombok.Getter;
import lombok.Setter;
import org.apache.ibatis.type.JdbcType;

/** 知识库下的 Markdown 文档及其索引状态。 */
@Getter
@Setter
@TableName(value = "knowledge_documents", autoResultMap = true)
public class KnowledgeDocumentEntity extends BaseEntity {
    @TableId(value = "id", type = IdType.INPUT)
    @TableField(typeHandler = UuidTypeHandler.class, jdbcType = JdbcType.OTHER)
    private UUID id;

    @TableField(typeHandler = UuidTypeHandler.class, jdbcType = JdbcType.OTHER)
    private UUID knowledgeBaseId;

    private String title;
    private String content;
    private String contentHash;
    private String indexStatus;
    private Integer chunkCount;
    private String indexError;
    private Instant indexedAt;

    @TableField(exist = false)
    private String sourceType;
    @TableField(exist = false)
    private String sourceUrl;
    @TableField(exist = false)
    private String readError;
}
