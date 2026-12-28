package com.dataagent.tool.ods;

import com.dataagent.model.ods.OdsDescribeArguments;
import java.sql.Connection;

public final class OdsDescribeTableTool extends OdsTool<OdsDescribeArguments> {
    public OdsDescribeTableTool(OdsSourceResolver sources, StarRocksConnections connections, OdsReceiptWriter writer,
            StarRocksCatalog catalog) {
        super(sources, connections, writer, catalog, "ods_describe_table",
                "读取所选 ODS 原生表的字段、键、分区、分桶及可选的建表定义。", OdsDescribeArguments.class);
    }

    @Override protected OdsDescribeArguments parse(String input) {
        OdsDescribeArguments args = arguments(input, OdsDescribeArguments.class);
        if (args.table() == null || args.table().isBlank()) throw invalidArguments();
        checkPage(args.offset(), args.limit());
        return args;
    }

    @Override protected Object read(OdsDescribeArguments args, Connection db, String schema) {
        return catalog.describe(db, schema, args.table(), args.offset() == null ? 0 : args.offset(),
                args.limit() == null ? 50 : args.limit(), Boolean.TRUE.equals(args.includeDdl()));
    }
}
