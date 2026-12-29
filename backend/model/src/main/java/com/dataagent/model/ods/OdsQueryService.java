package com.dataagent.model.ods;

import java.util.UUID;

public interface OdsQueryService {
    Object query(UUID userId, OdsSelection selection, String sql);
}
