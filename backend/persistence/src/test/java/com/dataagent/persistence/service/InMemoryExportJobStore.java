package com.dataagent.persistence.service;

import com.dataagent.model.export.ExportJobStatus;
import com.dataagent.persistence.entity.ExportJobEntity;
import com.dataagent.persistence.mapper.ExportJobMapper;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

final class InMemoryExportJobStore {
    private static final Set<String> ACTIVE_STATUSES = Set.of("PENDING", "EXPORTING_DATA", "FORMATTING");
    private final Map<UUID, ExportJobEntity> rows = new HashMap<>();

    ExportJobMapper mapper() {
        return (ExportJobMapper) Proxy.newProxyInstance(
                ExportJobMapper.class.getClassLoader(),
                new Class<?>[]{ExportJobMapper.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "insert" -> {
                        ExportJobEntity entity = (ExportJobEntity) args[0];
                        if (entity.getCreatedAt() == null) {
                            entity.setCreatedAt(Instant.now());
                        }
                        entity.setDeleted(Boolean.FALSE);
                        rows.put(entity.getId(), entity);
                        yield 1;
                    }
                    case "findOwned" -> {
                        UUID jobId = (UUID) args[0];
                        UUID userId = (UUID) args[1];
                        ExportJobEntity found = rows.get(jobId);
                        yield found != null && userId.equals(found.getUserId()) && !Boolean.TRUE.equals(found.getDeleted()) ? found : null;
                    }
                    case "selectNextClaimable" -> {
                        Instant now = (Instant) args[0];
                        yield rows.values().stream()
                                .filter(row -> !Boolean.TRUE.equals(row.getDeleted()))
                                .filter(row -> ACTIVE_STATUSES.contains(row.getStatus()))
                                .filter(row -> row.getLeaseUntil() == null || !row.getLeaseUntil().isAfter(now))
                                .min(Comparator.comparing(ExportJobEntity::getCreatedAt))
                                .orElse(null);
                    }
                    case "updateLease" -> {
                        ExportJobEntity row = rows.get((UUID) args[0]);
                        row.setLeaseOwner((String) args[1]);
                        row.setLeaseUntil((Instant) args[2]);
                        yield 1;
                    }
                    case "updateExportingData" -> {
                        ExportJobEntity row = rows.get((UUID) args[0]);
                        row.setStatus(ExportJobStatus.EXPORTING_DATA.name());
                        row.setRawPrefix((String) args[1]);
                        yield 1;
                    }
                    case "updateFormatting" -> {
                        ExportJobEntity row = rows.get((UUID) args[0]);
                        row.setStatus(ExportJobStatus.FORMATTING.name());
                        row.setExportedRowCount((Long) args[1]);
                        row.setFormatScriptKey((String) args[2]);
                        row.setK8sJobName((String) args[3]);
                        yield 1;
                    }
                    case "updateSucceeded" -> {
                        ExportJobEntity row = rows.get((UUID) args[0]);
                        row.setStatus(ExportJobStatus.SUCCEEDED.name());
                        row.setFileName((String) args[1]);
                        row.setOutputObjectKey((String) args[2]);
                        row.setRowCount((Long) args[3]);
                        row.setFileSizeBytes((Long) args[4]);
                        row.setPartCount((Integer) args[5]);
                        row.setExpiresAt((Instant) args[6]);
                        row.setLeaseOwner(null);
                        row.setLeaseUntil(null);
                        yield 1;
                    }
                    case "updateFailed" -> {
                        ExportJobEntity row = rows.get((UUID) args[0]);
                        row.setStatus(ExportJobStatus.FAILED.name());
                        row.setErrorMessage((String) args[1]);
                        row.setLeaseOwner(null);
                        row.setLeaseUntil(null);
                        yield 1;
                    }
                    case "selectExpiredSucceeded" -> {
                        Instant now = (Instant) args[0];
                        int limit = (Integer) args[1];
                        yield rows.values().stream()
                                .filter(row -> !Boolean.TRUE.equals(row.getDeleted()))
                                .filter(row -> ExportJobStatus.SUCCEEDED.name().equals(row.getStatus()))
                                .filter(row -> row.getExpiresAt() != null && !row.getExpiresAt().isAfter(now))
                                .limit(limit)
                                .toList();
                    }
                    case "updateExpired" -> {
                        ExportJobEntity row = rows.get((UUID) args[0]);
                        row.setStatus(ExportJobStatus.EXPIRED.name());
                        yield 1;
                    }
                    default -> throw new UnsupportedOperationException(method.getName());
                });
    }
}
