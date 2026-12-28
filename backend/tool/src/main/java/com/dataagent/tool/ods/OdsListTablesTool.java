package com.dataagent.tool.ods;

import com.dataagent.model.ods.OdsListArguments;
import java.sql.Connection;

public final class OdsListTablesTool extends OdsTool<OdsListArguments> {
    public OdsListTablesTool(OdsSourceResolver sources, StarRocksConnections connections, OdsReceiptWriter writer,
            StarRocksCatalog catalog) {
        super(sources, connections, writer, catalog, "ods_list_tables",
                "在用户选定的 StarRocks ODS 库中查找可读原生表，不含视图和外部表。", OdsListArguments.class);
    }

    @Override protected OdsListArguments parse(String input) {
        OdsListArguments args = arguments(input, OdsListArguments.class);
        checkPage(args.offset(), args.limit());
        return args;
    }

    @Override protected Object read(OdsListArguments args, Connection db, String schema) {
        return catalog.list(db, schema, args.keyword(), args.offset() == null ? 0 : args.offset(),
                args.limit() == null ? 50 : args.limit());
    }
}
