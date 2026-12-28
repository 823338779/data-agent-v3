package com.dataagent.tool.ods;

import com.dataagent.model.ods.OdsSqlArguments;
import com.dataagent.model.ods.OdsPreparedSql;
import java.sql.Connection;

public final class OdsQuerySqlTool extends OdsTool<OdsSqlArguments> {
    private final OdsSqlPolicy policy;
    private final OdsQueryRunner runner;

    public OdsQuerySqlTool(OdsSourceResolver sources, StarRocksConnections connections, OdsReceiptWriter writer,
            StarRocksCatalog catalog, OdsSqlPolicy policy, OdsQueryRunner runner) {
        super(sources, connections, writer, catalog, "ods_query_sql",
                "只在本会话所选 ODS 库内执行单条只读 SQL，核实字段、粒度或关联，优先聚合。", OdsSqlArguments.class);
        this.policy = policy;
        this.runner = runner;
    }

    @Override protected OdsSqlArguments parse(String input) {
        OdsSqlArguments args = arguments(input, OdsSqlArguments.class);
        if (args.sql() == null || args.sql().isBlank()
                || args.limit() != null && (args.limit() < 1 || args.limit() > 500)) throw invalidArguments();
        return args;
    }

    @Override protected Object read(OdsSqlArguments args, Connection db, String schema) {
        int limit = args.limit() == null ? 100 : args.limit();
        OdsPreparedSql query = policy.prepare(schema, args.sql(), limit, name -> catalog.requireTable(db, schema, name));
        return runner.read(db, query, limit);
    }
}
