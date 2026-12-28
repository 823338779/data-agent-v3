package com.dataagent.app.ods;

import static org.junit.jupiter.api.Assertions.*;

import com.dataagent.model.ods.*;
import com.dataagent.tool.ods.*;
import java.sql.*;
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
}
