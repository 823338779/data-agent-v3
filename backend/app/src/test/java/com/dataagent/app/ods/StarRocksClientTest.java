package com.dataagent.app.ods;

import static org.junit.jupiter.api.Assertions.*;

import com.dataagent.model.account.AccountException;
import com.dataagent.model.ods.OdsConnection;
import java.util.List;
import org.junit.jupiter.api.Test;

class StarRocksClientTest {
    private final StarRocksClient client = new StarRocksClient();

    @Test
    void acceptsAccountEndpointsWithoutServerConfiguration() {
        client.validate("shop.example", 19030, "ods_shop");
        client.validate("10.0.0.8", 9030, "ods");
        client.validate("warehouse", 9030, "information_schema");
    }

    @Test
    void rejectsInvalidConnectionFieldsBeforeConnecting() {
        for (String host : List.of("warehouse,other", "warehouse/path", "warehouse?x", "jdbc:mysql://warehouse")) {
            assertEquals("ODS_INVALID_ENDPOINT", assertThrows(AccountException.class,
                    () -> client.open(input(host, 9030, "ods"))).code());
        }
        for (int port : List.of(0, 65536)) {
            assertEquals("ODS_INVALID_ENDPOINT", assertThrows(AccountException.class,
                    () -> client.open(input("warehouse", port, "ods"))).code());
        }
        for (String schema : List.of("other.ods", "ods?sslMode=DISABLED", "ods/other", "ods#")) {
            assertEquals("ODS_INVALID_SCHEMA", assertThrows(AccountException.class,
                    () -> client.open(input("warehouse", 9030, schema))).code());
        }
    }

    @Test
    void hidesSecrets() {
        assertFalse(input("warehouse", 9030, "ods").toString().contains("reader-secret"));
    }

    private OdsConnection input(String host, int port, String schema) {
        return new OdsConnection(host, port, schema, "reader", "reader-secret");
    }
}
