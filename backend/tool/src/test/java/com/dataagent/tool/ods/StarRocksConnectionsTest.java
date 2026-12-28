package com.dataagent.tool.ods;

import static org.junit.jupiter.api.Assertions.*;

import com.dataagent.model.ods.OdsConnection;
import com.dataagent.model.ods.OdsEndpoint;
import java.util.List;
import org.junit.jupiter.api.Test;

class StarRocksConnectionsTest {
    private final StarRocksConnections connections = new StarRocksConnections(
            List.of(new OdsEndpoint("warehouse", 9030, false)));

    @Test
    void onlyConfiguredEndpoint() {
        connections.validate("Warehouse", 9030, "ods_shop");
        for (String host : List.of("warehouse,other", "warehouse/path", "warehouse?x", "jdbc:mysql://warehouse", "other")) {
            assertThrows(OdsException.class, () -> connections.open(input(host, 9030, "ods")));
        }
        assertThrows(OdsException.class, () -> connections.open(input("warehouse", 3306, "ods")));
        for (String schema : List.of("INFORMATION_SCHEMA", "mysql", "sys", "statistics", "_statistics_",
                "other.ods", "ods?sslMode=DISABLED", "ods/other", "ods#")) {
            assertThrows(OdsException.class, () -> connections.open(input("warehouse", 9030, schema)));
        }
        assertThrows(OdsException.class, () -> new StarRocksConnections(List.of()).open(input("warehouse", 9030, "ods")));
    }

    @Test
    void hidesSecrets() {
        assertFalse(input("warehouse", 9030, "ods").toString().contains("reader-secret"));
    }

    private OdsConnection input(String host, int port, String schema) {
        return new OdsConnection(host, port, schema, "reader", "reader-secret");
    }
}
