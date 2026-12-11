package com.dataagent.app.api;

import com.dataagent.persistence.entity.ExportJobEntity;
import com.dataagent.persistence.service.ExportJobPersistenceService;
import java.util.Optional;
import java.util.UUID;

final class OwnedExportJobTestPersistence extends ExportJobPersistenceService {
    private final ExportJobEntity entity;

    OwnedExportJobTestPersistence(ExportJobEntity entity) {
        super(null);
        this.entity = entity;
    }

    @Override
    public Optional<ExportJobEntity> findOwned(UUID jobId, UUID userId) {
        return entity.getId().equals(jobId) && entity.getUserId().equals(userId)
                ? Optional.of(entity)
                : Optional.empty();
    }
}
