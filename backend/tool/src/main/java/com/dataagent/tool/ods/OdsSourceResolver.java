package com.dataagent.tool.ods;

import com.dataagent.model.ods.OdsConnection;
import com.dataagent.model.ods.OdsSelection;
import java.util.UUID;

public interface OdsSourceResolver {
    OdsConnection resolve(UUID userId, OdsSelection selection);
    boolean current(UUID userId, OdsSelection selection);
}
