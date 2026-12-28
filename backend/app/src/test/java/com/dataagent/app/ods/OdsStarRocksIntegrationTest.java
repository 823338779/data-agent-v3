package com.dataagent.app.ods;

import static org.junit.jupiter.api.Assertions.*;

import com.dataagent.model.ods.*;
import com.dataagent.tool.ods.*;
import java.sql.*;
import com.dataagent.model.account.AccountException;
import java.util.UUID;
import java.util.List;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

@EnabledIfSystemProperty(named = "ods.starrocks.tests", matches = "true")
class OdsStarRocksIntegrationTest {
    private static StarRocksFixture fixture;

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
        try (Connection db = fixture.connections().open(reader);
                Statement statement = db.createStatement();
                ResultSet row = statement.executeQuery("SELECT DATABASE()")) {
            assertTrue(row.next());
            assertEquals("ods_shop", row.getString(1));
        }
        OdsConnection wrong = new OdsConnection(reader.host(), reader.port(), reader.schema(), reader.username(), "wrong");
        OdsException failure = assertThrows(OdsException.class, () -> fixture.connections().open(wrong));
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
        try (Connection db = fixture.connections().open(fixture.reader(true))) {
            List<String> names = catalog.list(db, "ods_shop", "order", 0, 50).items().stream().map(OdsTable::name).toList();
            assertEquals(List.of("orders"), names);
            assertEquals("line_items-1", catalog.list(db, "ods_shop", "_", 0, 1).items().get(0).name());
            assertEquals(0, catalog.list(db, "ods_shop", "%", 0, 1).items().size());
            assertEquals(2L, catalog.count(db, "ods_shop"));
            assertEquals(1, catalog.list(db, "ods_shop", null, 0, 1).nextOffset());
            assertNull(catalog.list(db, "ods_shop", null, 1, 1).nextOffset());
            assertEquals("line_items-1", catalog.requireTable(db, "ods_shop", "line_items-1"));
            for (String table : List.of("order_view", "other.orders", "missing", "orders`", "ORDERS")) {
                assertThrows(OdsException.class, () -> catalog.requireTable(db, "ods_shop", table));
            }
        }
        try (Connection db = fixture.connections().open(fixture.reader(false))) {
            assertThrows(OdsException.class, () -> catalog.requireTable(db, "ods_shop", "order_view"));
            assertEquals(0L, catalog.count(db, "empty_ods"));
        }
    }

    @Test
    void readsOrderedColumns() throws SQLException {
        StarRocksCatalog catalog = new StarRocksCatalog();
        try (Connection db = fixture.connections().open(fixture.reader(false))) {
            OdsTableDetail detail = catalog.describe(db, "ods_shop", "orders", 0, 1, false);
            assertEquals("order_id", detail.columns().items().get(0).name());
            assertEquals(1, detail.columns().nextOffset());
            assertNull(detail.ddl());
            assertTrue(detail.keyModel().startsWith("DUP"));
            assertTrue(detail.distributionKey().contains("order_id"));
            OdsTableDetail last = catalog.describe(db, "ods_shop", "orders", 1, 1, true);
            OdsColumn amount = last.columns().items().get(0);
            assertEquals("金额", amount.comment());
            assertTrue(amount.type().replace(" ", "").contains("(18,2)"));
            assertTrue(amount.nullable());
            assertNull(last.columns().nextOffset());
            assertTrue(last.ddl().contains("order_id"));
            assertFalse(last.ddl().contains("replication_num"));
        }
    }

    @Test
    void testsCurrentFormAndRejectsForbiddenSchema() {
        OdsSourceService service = new OdsSourceService(null, null, null, fixture.connections(), new StarRocksCatalog());
        OdsConnection reader = fixture.reader(false);
        UUID userId = UUID.randomUUID();
        OdsSourceInput form = new OdsSourceInput(null, null, null, reader.host(), reader.port(),
                "ods_shop", reader.username(), reader.password());
        assertTrue(service.test(userId, form).visibleTableCount() >= 1);
        OdsSourceInput forbidden = new OdsSourceInput(null, null, null, reader.host(), reader.port(),
                "other", reader.username(), reader.password());
        assertEquals("ODS_FORBIDDEN", assertThrows(AccountException.class, () -> service.test(userId, forbidden)).code());
    }
}
