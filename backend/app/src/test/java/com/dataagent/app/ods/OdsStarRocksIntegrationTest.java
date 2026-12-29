package com.dataagent.app.ods;

import static org.junit.jupiter.api.Assertions.*;

import com.dataagent.model.ods.*;
import com.dataagent.tool.ods.*;
import java.sql.*;
import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.tool.ToolReceiptResult;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.model.ToolContext;
import java.util.Map;
import com.dataagent.model.account.AccountException;
import java.util.UUID;
import java.util.List;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import tools.jackson.databind.json.JsonMapper;

@EnabledIfSystemProperty(named = "ods.starrocks.tests", matches = "true")
class OdsStarRocksIntegrationTest implements OdsSourceResolver {
    private static StarRocksFixture fixture;
    private final StarRocksConnections connections = new StarRocksConnections();

    @BeforeAll
    static void start() throws Exception {
        fixture = new StarRocksFixture();
        fixture.start();
    }

    @AfterAll
    static void stop() {
        fixture.close();
    }

    @Test
    void connectsToSelectedDatabase() throws SQLException {
        OdsConnection reader = fixture.reader(false);
        try (Connection db = connections.open(reader);
                Statement statement = db.createStatement();
                ResultSet row = statement.executeQuery("SELECT DATABASE()")) {
            assertTrue(row.next());
            assertEquals("ods_shop", row.getString(1));
        }
        OdsConnection wrong = new OdsConnection(reader.host(), reader.port(), reader.schema(), reader.username(), "wrong");
        OdsException failure = assertThrows(OdsException.class, () -> connections.open(wrong));
        assertEquals("ODS_AUTH_FAILED", failure.code());
        for (String secret : java.util.List.of(reader.host(), reader.username(), "wrong")) {
            assertFalse(failure.toString().contains(secret));
        }
    }

    @Test
    void restrictsDirectoryEvenForBroadReader() throws Exception {
        fixture.execute("CREATE VIEW ods_shop.order_view AS SELECT * FROM other.orders; "
                + "GRANT SELECT ON VIEW ods_shop.order_view TO USER broad_reader; "
                + "CREATE TABLE ods_shop.`line_items-1` LIKE ods_shop.orders; CREATE DATABASE empty_ods");
        StarRocksCatalog catalog = new StarRocksCatalog();
        try (Connection db = connections.open(fixture.reader(true))) {
            List<String> names = catalog.list(db, "ods_shop", "%order%", 0, 50).items().stream().map(OdsTable::name).toList();
            assertEquals(List.of("orders"), names);
            assertEquals("line_items-1", catalog.list(db, "ods_shop", "line%", 0, 1).items().get(0).name());
            assertEquals(0, catalog.list(db, "ods_shop", "missing%", 0, 1).items().size());
            assertEquals(2L, catalog.count(db, "ods_shop"));
            assertEquals(1, catalog.list(db, "ods_shop", null, 0, 1).nextOffset());
            assertNull(catalog.list(db, "ods_shop", null, 1, 1).nextOffset());
            assertEquals("line_items-1", catalog.requireTable(db, "ods_shop", "line_items-1"));
            for (String table : List.of("order_view", "other.orders", "missing", "orders`", "ORDERS")) {
                assertThrows(OdsException.class, () -> catalog.requireTable(db, "ods_shop", table));
            }
        }
        try (Connection db = connections.open(fixture.reader(false))) {
            assertThrows(OdsException.class, () -> catalog.requireTable(db, "ods_shop", "order_view"));
            assertEquals(0L, catalog.count(db, "empty_ods"));
        }
    }

    @Test
    void readsOrderedColumns() throws SQLException {
        StarRocksCatalog catalog = new StarRocksCatalog();
        try (Connection db = connections.open(fixture.reader(false))) {
            OdsTableDetail detail = catalog.describe(db, "ods_shop", "orders", 0, 1);
            assertEquals("order_id", detail.columns().items().get(0).name());
            assertEquals(1, detail.columns().nextOffset());
            assertTrue(detail.keyModel().startsWith("DUP"));
            assertTrue(detail.distributionKey().contains("order_id"));
            OdsTableDetail last = catalog.describe(db, "ods_shop", "orders", 1, 1);
            OdsColumn amount = last.columns().items().get(0);
            assertEquals("金额", amount.comment());
            assertTrue(amount.type().replace(" ", "").contains("(18,2)"));
            assertTrue(amount.nullable());
            assertNull(last.columns().nextOffset());
        }
    }

    @Test
    void testsCurrentFormAndRejectsForbiddenSchema() {
        OdsSourceService service = new OdsSourceService(null, null, null, connections, new StarRocksCatalog());
        OdsConnection reader = fixture.reader(false);
        UUID userId = UUID.randomUUID();
        OdsSourceInput form = JsonMapper.builder().build().convertValue(Map.of(
                "host", reader.host(), "port", reader.port(), "schema", "ods_shop",
                "username", reader.username(), "password", reader.password()), OdsSourceInput.class);
        assertTrue(service.test(userId, form).visibleTableCount() >= 1);
        OdsSourceInput forbidden = new OdsSourceInput(null, null, null, reader.host(), reader.port(),
                "other", reader.username(), reader.password(), false);
        assertEquals("ODS_FORBIDDEN", assertThrows(AccountException.class, () -> service.test(userId, forbidden)).code());
    }

    private OdsQueryResult query(String sql, int limit) throws SQLException {
        try (Connection db = connections.open(fixture.reader(true))) {
            StarRocksCatalog catalog = new StarRocksCatalog();
            OdsPreparedSql prepared = new OdsSqlPolicy().parse("ods_shop", sql, limit, null,
                    name -> catalog.requireTable(db, "ods_shop", name)).preparedSql();
            return new OdsQueryRunner().read(db, prepared, limit);
        }
    }

    @Test void limitsRowsWithoutFalsePositive() throws Exception {
        fixture.execute("CREATE TABLE ods_shop.numbers (id BIGINT) DUPLICATE KEY(id) DISTRIBUTED BY HASH(id) "
                + "BUCKETS 1 PROPERTIES ('replication_num'='1'); "
                + "INSERT INTO ods_shop.numbers SELECT generate_series FROM TABLE(generate_series(1, 501))");
        try {
            assertRowLimits();
        } finally {
            fixture.execute("DROP TABLE ods_shop.numbers");
        }
    }

    private void assertRowLimits() throws SQLException {
        for (int limit : List.of(1, 100, 500)) {
            OdsQueryResult exact = query("SELECT id FROM numbers WHERE id<=" + limit, limit);
            assertEquals(limit, exact.returnedRows());
            assertFalse(exact.truncated());
            OdsQueryResult more = query("SELECT id FROM numbers ORDER BY id", limit);
            assertEquals(limit, more.returnedRows());
            assertTrue(more.truncated());
            assertEquals("ROW_LIMIT", more.reason());
        }
        assertFalse(query("SELECT id FROM numbers LIMIT 1", 100).truncated());
    }

    @Test void executesOnlyPreparedProjection() throws SQLException {
        OdsQueryResult data = query("WITH orders AS (SELECT * FROM ods_shop.orders) "
                + "SELECT a.order_id FROM orders a JOIN orders b ON a.order_id=b.order_id WHERE a.amount>0", 10);
        assertEquals(1, data.returnedRows());
        assertEquals("101", data.rows().get(0).get(0).toString());
        assertFalse(data.rows().toString().contains("999"));
        OdsException error = assertThrows(OdsException.class, () -> query("SELECT unknown_field FROM orders", 1));
        assertTrue(error.getMessage().contains("unknown_field"), error.getMessage());
        assertTrue(error.getMessage().contains("DESC"));
    }

    @Test void keepsPrecisionAndNull() throws SQLException {
        OdsQueryResult data = query("SELECT CAST('10000000000000000.01' AS DECIMAL(20,2)) AS v, NULL AS v, "
                + "CAST('9007199254740993' AS BIGINT) AS b FROM orders", 1);
        assertEquals(List.of("v", "v", "b"), data.columns().stream().map(OdsResultColumn::name).toList());
        List<Object> cells = data.rows().get(0);
        assertEquals("10000000000000000.01", cells.get(0));
        assertNull(cells.get(1));
        assertEquals("9007199254740993", cells.get(2));
    }

    @Test void interruptedReadIsCancelled() throws SQLException {
        try (Connection db = connections.open(fixture.reader(false))) {
            OdsPreparedSql prepared = new OdsSqlPolicy().parse("ods_shop", "SELECT 1", 1, null, name -> name).preparedSql();
            Thread.currentThread().interrupt();
            try {
                assertEquals("ODS_CANCELLED", assertThrows(OdsException.class,
                        () -> new OdsQueryRunner().read(db, prepared, 1)).code());
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
        }
    }

    private boolean current = true;
    private final UUID owner = UUID.randomUUID();
    private final OdsSelection selection = new OdsSelection(UUID.randomUUID(), 1);

    @Override public OdsConnection resolve(UUID user, OdsSelection request) {
        assertEquals(owner, user);
        assertEquals(selection, request);
        return fixture.reader(true);
    }

    @Override public boolean current(UUID user, OdsSelection request) {
        assertEquals(owner, user);
        assertEquals(selection, request);
        return current;
    }

    private final OdsQueryTool tool = new OdsQueryTool(this, connections, new OdsReceiptWriter(),
            new StarRocksCatalog(), new OdsSqlPolicy(), new OdsQueryRunner());

    private ToolContext context() {
        OdsBinding binding = new OdsBinding(selection.dataSourceId(), 1L, "店铺", "ods_shop", false);
        return new ToolContext(Map.of(OdsBinding.CONTEXT_KEY, binding,
                AccountToolContext.TOOL_CONTEXT_KEY, new AccountToolContext(owner, null, null, 1, null)));
    }

    @Test void modelCanQualifyAmbiguousColumnAndRetryInSameSession() {
        ToolContext context = context();
        ToolCall ambiguous = new ToolCall("bad", "function", OdsQueryTool.NAME, """
                {"sql":"SELECT COUNT(DISTINCT order_id) FROM orders i JOIN orders o ON i.order_id=o.order_id WHERE i.amount > 7.89"}
                """);
        ToolReceiptResult failed = (ToolReceiptResult) tool.invoke(ambiguous, context);
        String body = failed.receipt().toToolResponse().responseData();
        assertTrue(failed.receipt().isError(), body);
        assertEquals("ODS_QUERY_FAILED", failed.receipt().attributes().get("odsError"));
        assertTrue(body.contains("Column 'order_id' is ambiguous"), body);
        assertTrue(body.contains("表别名"));
        OdsConnection reader = fixture.reader(true);
        for (String secret : List.of(reader.password(), reader.username(), reader.host(), reader.schema(),
                "7.89", "SELECT", "orders")) assertFalse(body.contains(secret), body);

        ToolCall corrected = new ToolCall("fixed", "function", OdsQueryTool.NAME, """
                {"sql":"SELECT COUNT(DISTINCT i.order_id) FROM orders i JOIN orders o ON i.order_id=o.order_id WHERE i.amount > 7.89"}
                """);
        ToolReceiptResult good = (ToolReceiptResult) tool.invoke(corrected, context);
        String result = good.receipt().toToolResponse().responseData();
        assertFalse(good.receipt().isError(), result);
        assertEquals(1, JsonMapper.builder().build().readTree(result).at("/data/rows/0/0").asInt());
    }

    @Test void revokedWhileReading() {
        ToolContext context = context();
        ToolReceiptResult tables = (ToolReceiptResult) tool.invoke(
                new ToolCall("c0", "function", OdsQueryTool.NAME, "{\"sql\":\"SHOW TABLES LIKE '%order%'\"}"), context);
        assertFalse(tables.receipt().isError());
        assertTrue(tables.receipt().toToolResponse().responseData().contains("orders"));
        ToolReceiptResult described = (ToolReceiptResult) tool.invoke(
                new ToolCall("c0b", "function", OdsQueryTool.NAME, "{\"sql\":\"DESC orders\"}"), context);
        assertFalse(described.receipt().isError());
        assertTrue(described.receipt().toToolResponse().responseData().contains("order_id"));
        ToolCall call = new ToolCall("c1", "function", OdsQueryTool.NAME, """
                {"sql":"SELECT a.order_id, sum(b.amount) FROM orders a JOIN orders b ON a.order_id=b.order_id GROUP BY a.order_id"}
                """);
        ToolReceiptResult good = (ToolReceiptResult) tool.invoke(call, context);
        String result = good.receipt().toToolResponse().responseData();
        assertFalse(good.receipt().isError(), result);
        assertTrue(result.contains("101"));
        OdsConnection reader = fixture.reader(true);
        for (String secret : List.of(reader.password(), reader.username(), reader.host())) assertFalse(result.contains(secret));
        current = false;
        ToolReceiptResult revoked = (ToolReceiptResult) tool.invoke(call, context);
        assertEquals("ODS_SOURCE_INVALID", revoked.receipt().attributes().get("odsError"));
        assertFalse(revoked.receipt().toToolResponse().responseData().contains("101"));
        ToolCall failing = new ToolCall("c2", "function", OdsQueryTool.NAME,
                "{\"sql\":\"SELECT unknown_field FROM orders\"}");
        ToolReceiptResult failed = (ToolReceiptResult) tool.invoke(failing, context);
        assertEquals("ODS_SOURCE_INVALID", failed.receipt().attributes().get("odsError"));
        current = true;
        ToolReceiptResult queryError = (ToolReceiptResult) tool.invoke(failing, context);
        assertEquals("ODS_QUERY_FAILED", queryError.receipt().attributes().get("odsError"));
    }
}
