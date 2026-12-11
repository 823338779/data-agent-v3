package com.dataagent.persistence.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.dataagent.persistence.JsonbTypeHandler;
import com.dataagent.persistence.UuidTypeHandler;
import lombok.Getter;
import lombok.Setter;
import org.apache.ibatis.type.JdbcType;

import java.time.Instant;
import java.util.UUID;

/** Excel 异步导出任务的持久状态、对象存储路径与多副本推进租约。 */
@Getter
@Setter
@TableName(value = "export_jobs", autoResultMap = true)
public class ExportJobEntity extends BaseEntity {
    @TableId(value = "id", type = IdType.INPUT)
    @TableField(typeHandler = UuidTypeHandler.class, jdbcType = JdbcType.OTHER)
    private UUID id;
    private String sessionId;
    private String toolCallId;
    private String status;
    private String sourceType;
    @TableField(typeHandler = UuidTypeHandler.class, jdbcType = JdbcType.OTHER)
    private UUID environmentId;
    @TableField(typeHandler = UuidTypeHandler.class, jdbcType = JdbcType.OTHER)
    private UUID buildId;
    private String fetchMode;
    @TableField(value = "query_payload_json", typeHandler = JsonbTypeHandler.class, jdbcType = JdbcType.OTHER)
    private String queryPayloadJson;
    private String formatScript;
    private String fileName;
    private String rawPrefix;
    private String formatScriptKey;
    private String k8sJobName;
    private String outputObjectKey;
    private Long exportedRowCount;
    private Long rowCount;
    private Long fileSizeBytes;
    private Integer partCount;
    private String errorMessage;
    private String leaseOwner;
    private Instant leaseUntil;
    private Instant expiresAt;
}
