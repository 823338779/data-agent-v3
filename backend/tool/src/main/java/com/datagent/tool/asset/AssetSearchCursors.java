package com.datagent.tool.asset;

import com.datagent.tool.ToolInputException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Component;

/** 为同一会话与构建的目录分页保留服务端游标。 */
@Component
public final class AssetSearchCursors {
    private static final int MAX_ENTRIES = 256;
    /** 按最近访问淘汰的本地游标映射。 */
    private final Map<String, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);

    synchronized String save(PlatformAssetTool.Scope scope, UUID buildId, String tool,
                             Map<String, Object> filters, String remoteCursor) {
        String cursor = UUID.randomUUID().toString();
        entries.put(cursor, new Entry(new Query(scope.sessionId(), buildId, tool, Map.copyOf(filters)), remoteCursor));
        if (entries.size() > MAX_ENTRIES) entries.remove(entries.keySet().iterator().next());
        return cursor;
    }

    synchronized String resolve(PlatformAssetTool.Scope scope, UUID buildId, String tool,
                                Map<String, Object> filters, String localCursor) {
        Entry entry = entries.get(localCursor);
        if (entry == null || !entry.query().equals(new Query(scope.sessionId(), buildId, tool, filters))) {
            throw new ToolInputException("目录游标已失效。保留当前筛选，删除 cursor 字段后重新请求首页。");
        }
        return entry.remoteCursor();
    }

    private record Query(/** 会话归属。 */ String session, /** 固定构建。 */ UUID build,
                         /** 目录工具名。 */ String tool, /** 去除分页字段的查询条件。 */ Map<String, Object> filters) {}
    private record Entry(/** 游标对应的查询。 */ Query query, /** 平台返回的游标。 */ String remoteCursor) {}
}
