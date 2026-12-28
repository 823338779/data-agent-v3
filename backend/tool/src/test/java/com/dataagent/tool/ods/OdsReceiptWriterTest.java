package com.dataagent.tool.ods;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;

import com.dataagent.model.ods.*;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.Collections;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class OdsReceiptWriterTest {
    private final OdsReceiptWriter writer = new OdsReceiptWriter();
    private final OdsBinding binding = new OdsBinding(UUID.randomUUID(), 1L, "订单", "ods_shop", false);
    private final JsonMapper json = JsonMapper.builder().build();
    private final String wide = "中文😀\"\n".repeat(900);

    @Test void utf8EnvelopeNeverSplitsRows() {
        OdsQueryResult data = new OdsQueryResult(List.of(new OdsResultColumn("备注", "VARCHAR")),
                Collections.nCopies(8, List.of(wide)), 8, false, null);
        String receipt = writer.success(binding, Instant.EPOCH, data);
        assertTrue(receipt.getBytes(UTF_8).length <= 65536);
        JsonNode tree = json.readTree(receipt);
        int kept = tree.at("/data/returnedRows").asInt();
        assertTrue(kept > 0 && kept < 8);
        assertEquals(kept, tree.at("/data/rows").size());
        assertEquals(wide, tree.at("/data/rows/0/0").asString());
        assertEquals("BYTE_LIMIT", tree.at("/data/reason").asString());
        assertFalse(receipt.contains(binding.dataSourceId().toString()));
        assertEquals("ods_shop", tree.at("/source/schema").asString());
        assertTrue(writer.error("ODS_TEST", wide.repeat(10)).getBytes(UTF_8).length <= 65536);
    }

    @Test void trimsWholeColumnsAndDropsDdlFirst() {
        OdsTable table = new OdsTable("orders", "BASE TABLE", "");
        OdsColumn column = new OdsColumn("备注", 1, "VARCHAR", true, null, wide);
        OdsTableDetail detail = new OdsTableDetail(table, new OdsPage<>(Collections.nCopies(10, column), 7, 17),
                null, null, null, null, wide.repeat(10), null);
        JsonNode data = json.readTree(writer.success(binding, Instant.EPOCH, detail)).get("data");
        assertTrue(data.path("ddl").isNull() || !data.has("ddl"));
        assertTrue(data.path("ddlNote").isString());
        int kept = data.at("/columns/items").size();
        assertTrue(kept > 0 && kept < 10);
        assertEquals(7 + kept, data.at("/columns/nextOffset").asInt());
        OdsPage<OdsTable> oversized = new OdsPage<>(
                List.of(new OdsTable("t", "BASE TABLE", wide.repeat(10))), 0, null);
        assertEquals("ODS_RESULT_TOO_LARGE", assertThrows(OdsException.class,
                () -> writer.success(binding, Instant.EPOCH, oversized)).code());
    }
}
