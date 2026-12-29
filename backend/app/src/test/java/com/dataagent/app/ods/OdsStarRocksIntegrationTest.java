package com.dataagent.app.ods;

import static org.junit.jupiter.api.Assertions.*;

import com.dataagent.model.account.AccountException;
import com.dataagent.model.account.AccountToolContext;
import com.dataagent.model.ods.*;
import com.dataagent.model.tool.ToolReceiptResult;
import com.dataagent.tool.ods.*;
import java.sql.*;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.ai.chat.messages.AssistantMessage.ToolCall;
import org.springframework.ai.chat.model.ToolContext;
import tools.jackson.databind.JsonNode;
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
        for (String secret : List.of(reader.host(), reader.username(), "wrong")) {
            assertFalse(failure.toString().contains(secret));
        }
    }

    @Test
    void returnsNativeMetadataAndReadsViews() throws Exception {
        fixture.execute("CREATE VIEW ods_shop.order_view AS SELECT * FROM other.orders; "
                + "GRANT SELECT ON VIEW ods_shop.order_view TO USER broad_reader");
        assertEquals("order_view", execute("SHOW TABLES LIKE 'order_view'").at("/rows/0/0").asString());
        assertEquals(999, execute("SELECT order_id FROM order_view").at("/rows/0/0").asInt());
        OdsSourceService service = new OdsSourceService(null, null, null, connections);
        OdsConnection reader = fixture.reader(true);
        OdsSourceInput input = new OdsSourceInput(null, null, null, reader.host(), reader.port(),
                reader.schema(), reader.username(), reader.password(), false);
        assertEquals(execute("SHOW TABLES").get("returnedRows").asLong(), service.test(owner, input).visibleTableCount());
        JsonNode columns = execute("DESC orders").get("rows");
        assertEquals("order_id", columns.at("/0/0").asString());
        assertEquals("amount", columns.at("/1/0").asString());
        assertTrue(execute("SHOW CREATE TABLE orders").at("/rows/0/1").asString().contains("金额"));
    }

    @Test
    void testsCurrentFormAndRejectsForbiddenSchema() {
        OdsSourceService service = new OdsSourceService(null, null, null, connections);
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

    private OdsQueryResult query(String sql) throws SQLException {
        try (Connection db = connections.open(fixture.reader(true))) {
            return assertInstanceOf(OdsQueryResult.class, new OdsQueryRunner().execute(db, sql));
        }
    }

    @Test void usesDefaultDatabaseAndReportsUnknownColumns() throws SQLException {
        OdsQueryResult data = query("WITH orders AS (SELECT * FROM ods_shop.orders) "
                + "SELECT a.order_id FROM orders a JOIN orders b ON a.order_id=b.order_id WHERE a.amount>0");
        assertEquals(1, data.returnedRows());
        assertEquals("101", data.rows().get(0).get(0).toString());
        OdsException error = assertThrows(OdsException.class, () -> query("SELECT unknown_field FROM orders"));
        assertTrue(error.getMessage().contains("unknown_field"), error.getMessage());
        assertTrue(error.getMessage().contains("DESC"));
    }

    @Test void databaseDeterminesWriteAccess() throws SQLException {
        try (Connection db = connections.open(fixture.reader(false))) {
            OdsException error = assertThrows(OdsException.class,
                    () -> new OdsQueryRunner().execute(db, "INSERT INTO orders VALUES (103, 0)"));
            assertEquals("ODS_FORBIDDEN", error.code());
        }
    }

    @Test void keepsPrecisionAndNull() throws SQLException {
        OdsQueryResult data = query("SELECT CAST('10000000000000000.01' AS DECIMAL(20,2)) AS v, NULL AS v, "
                + "CAST('9007199254740993' AS BIGINT) AS b FROM orders");
        assertEquals(List.of("v", "v", "b"), data.columns().stream().map(OdsResultColumn::name).toList());
        List<Object> cells = data.rows().get(0);
        assertEquals("10000000000000000.01", cells.get(0));
        assertNull(cells.get(1));
        assertEquals("9007199254740993", cells.get(2));
    }

    @Test void interruptedReadIsCancelled() throws SQLException {
        try (Connection db = connections.open(fixture.reader(false))) {
            Thread.currentThread().interrupt();
            try {
                assertEquals("ODS_CANCELLED", assertThrows(OdsException.class,
                        () -> new OdsQueryRunner().execute(db, "SELECT 1")).code());
                assertTrue(Thread.currentThread().isInterrupted());
            } finally {
                Thread.interrupted();
            }
        }
    }

    private boolean current = true;
    private final UUID owner = UUID.randomUUID();
    private final OdsSelection selection = new OdsSelection(UUID.randomUUID(), 1);

    @Override public Connection open(UUID user, OdsSelection request) {
        assertEquals(owner, user);
        assertEquals(selection, request);
        return connections.open(fixture.reader(true));
    }

    @Override public boolean current(UUID user, OdsSelection request) {
        assertEquals(owner, user);
        assertEquals(selection, request);
        return current;
    }

    private final OdsQueryTool tool = new OdsQueryTool(this, new OdsQueryRunner());

    private ToolContext context() {
        OdsBinding binding = new OdsBinding(selection.dataSourceId(), 1L, "店铺", "ods_shop", false);
        return new ToolContext(Map.of(OdsBinding.CONTEXT_KEY, binding,
                AccountToolContext.TOOL_CONTEXT_KEY, new AccountToolContext(owner, null, null, 1, null)));
    }

    private JsonNode execute(String sql) {
        String arguments = JsonMapper.shared().writeValueAsString(Map.of("sql", sql));
        ToolCall call = new ToolCall("sql", "function", OdsQueryTool.NAME, arguments);
        ToolReceiptResult result = (ToolReceiptResult) tool.invoke(call, context());
        String body = result.receipt().toToolResponse().responseData();
        assertFalse(result.receipt().isError(), body);
        return JsonMapper.shared().readTree(body).get("data");
    }

    @Test void runsNativeDateFunctionsAndCrossDatabaseSql() {
        JsonNode data = execute("""
                /* dim_date */ SELECT order_id, YEAR(DATE_ADD(CAST('2020-12-31' AS DATE), INTERVAL 1 DAY)),
                    WEEK(CAST('2021-01-01' AS DATE), 3), LPAD('5', 2, '0')
                FROM other.orders
                """);
        assertEquals(999, data.at("/rows/0/0").asInt());
        assertEquals(2021, data.at("/rows/0/1").asInt());
        assertEquals(53, data.at("/rows/0/2").asInt());
        assertEquals("05", data.at("/rows/0/3").asString());
    }

    @Test void usesTheBoundDatabaseWithoutAppendingConnectionMetadata() {
        String body = tool.call("{\"sql\":\"SELECT order_id FROM orders\"}", context());
        assertEquals(101, JsonMapper.shared().readTree(body).at("/data/rows/0/0").asInt());
        assertFalse(body.contains("ods_shop"), body);
        assertFalse(body.contains("店铺"), body);
        assertEquals("ods_shop", execute("SELECT DATABASE()").at("/rows/0/0").asString());
    }

    @Test void returnsAllRowsAndWideValuesWithoutAddingLimits() {
        JsonNode data = execute("SELECT generate_series, REPEAT('x', 256) FROM TABLE(generate_series(1, 501))");
        assertEquals(501, data.get("returnedRows").asInt());
        assertEquals(501, data.get("rows").size());
        assertEquals("x".repeat(256), data.at("/rows/500/1").asString());
        assertEquals(33000, execute("SELECT LENGTH('" + "x".repeat(33000) + "')").at("/rows/0/0").asInt());
    }

    @Test void returnsResultsAndAffectedRowsInStatementOrder() throws Exception {
        fixture.execute("GRANT CREATE TABLE ON DATABASE ods_shop TO USER broad_reader");
        JsonNode created = execute("""
                CREATE TABLE ods_shop.sql_writes (id BIGINT) DUPLICATE KEY(id)
                DISTRIBUTED BY HASH(id) BUCKETS 1 PROPERTIES ('replication_num'='1')
                """);
        assertEquals(0, created.get("affectedRows").asInt());
        fixture.execute("GRANT INSERT ON TABLE ods_shop.sql_writes TO USER broad_reader");
        JsonNode results = execute("""
                SELECT 'a;b';
                INSERT INTO sql_writes VALUES (1), (2);
                SELECT SUM(id) FROM sql_writes;
                """);
        assertEquals(3, results.size());
        assertEquals("a;b", results.at("/0/rows/0/0").asString());
        assertEquals(2, results.at("/1/affectedRows").asInt());
        assertEquals(3, results.at("/2/rows/0/0").asInt());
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
