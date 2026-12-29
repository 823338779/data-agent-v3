package com.dataagent.tool.ods;

import com.dataagent.model.ods.OdsSelection;
import java.sql.Connection;
import java.util.UUID;

/** 由业务侧按当前用户的会话绑定打开连接。 */
public interface OdsSourceResolver {
    Connection open(UUID userId, OdsSelection selection);
    boolean current(UUID userId, OdsSelection selection);
}
