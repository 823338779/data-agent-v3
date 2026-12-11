package com.dataagent.persistence.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.dataagent.persistence.entity.ExportJobEntity;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

@Mapper
public interface ExportJobMapper extends BaseMapper<ExportJobEntity> {

    @Select("SELECT * FROM export_jobs WHERE id = #{jobId} AND user_id = #{userId} AND is_deleted = false")
    ExportJobEntity findOwned(@Param("jobId") UUID jobId, @Param("userId") UUID userId);

    @Select("SELECT * FROM export_jobs "
            + "WHERE status IN ('PENDING','EXPORTING_DATA','FORMATTING') "
            + "AND is_deleted = false "
            + "AND (lease_until IS NULL OR lease_until <= #{now}) "
            + "ORDER BY created_at ASC "
            + "FOR UPDATE SKIP LOCKED LIMIT 1")
    ExportJobEntity selectNextClaimable(@Param("now") Instant now);

    @Update("UPDATE export_jobs SET lease_owner = #{leaseOwner}, lease_until = #{leaseUntil} WHERE id = #{jobId}")
    int updateLease(@Param("jobId") UUID jobId, @Param("leaseOwner") String leaseOwner, @Param("leaseUntil") Instant leaseUntil);

    @Update("UPDATE export_jobs SET status = 'EXPORTING_DATA', raw_prefix = #{rawPrefix} WHERE id = #{jobId}")
    int updateExportingData(@Param("jobId") UUID jobId, @Param("rawPrefix") String rawPrefix);

    @Update("UPDATE export_jobs SET status = 'FORMATTING', exported_row_count = #{exportedRowCount}, "
            + "format_script_key = #{formatScriptKey}, k8s_job_name = #{k8sJobName}, "
            + "lease_owner = NULL, lease_until = NULL WHERE id = #{jobId}")
    int updateFormatting(@Param("jobId") UUID jobId, @Param("exportedRowCount") long exportedRowCount,
            @Param("formatScriptKey") String formatScriptKey, @Param("k8sJobName") String k8sJobName);

    @Update("UPDATE export_jobs SET status = 'SUCCEEDED', file_name = #{fileName}, output_object_key = #{outputObjectKey}, "
            + "row_count = #{rowCount}, file_size_bytes = #{fileSizeBytes}, part_count = #{partCount}, "
            + "expires_at = #{expiresAt}, lease_owner = NULL, lease_until = NULL WHERE id = #{jobId}")
    int updateSucceeded(@Param("jobId") UUID jobId, @Param("fileName") String fileName,
            @Param("outputObjectKey") String outputObjectKey, @Param("rowCount") long rowCount,
            @Param("fileSizeBytes") long fileSizeBytes, @Param("partCount") int partCount,
            @Param("expiresAt") Instant expiresAt);

    @Update("UPDATE export_jobs SET status = 'FAILED', error_message = #{errorMessage}, "
            + "lease_owner = NULL, lease_until = NULL WHERE id = #{jobId}")
    int updateFailed(@Param("jobId") UUID jobId, @Param("errorMessage") String errorMessage);

    @Select("SELECT * FROM export_jobs WHERE status = 'SUCCEEDED' AND is_deleted = false "
            + "AND expires_at IS NOT NULL AND expires_at <= #{now} ORDER BY expires_at ASC LIMIT #{batchLimit}")
    List<ExportJobEntity> selectExpiredSucceeded(@Param("now") Instant now, @Param("batchLimit") int batchLimit);

    @Update("UPDATE export_jobs SET status = 'EXPIRED' WHERE id = #{jobId}")
    int updateExpired(@Param("jobId") UUID jobId);
}
