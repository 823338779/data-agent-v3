package com.dataagent.tool.ods;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class OdsDdlTest {
    @Test
    void dropsUnsafeDdlProperties() {
        String secret = "private-token";
        String columns = "CREATE TABLE `orders` (\n `id` bigint COMMENT 'PROPERTIES ( )'\n)";
        String ddl = OdsDdl.safeDefinition(columns + " ENGINE=OLAP DUPLICATE KEY(`id`)\nPROPERTIES("
                + "'password'='" + secret + "')");
        assertTrue(ddl.startsWith(columns));
        assertFalse(ddl.contains(secret));
        assertNull(OdsDdl.safeDefinition(columns + " ENGINE=MYSQL PROPERTIES ('url'='secret')"));
        assertNull(OdsDdl.safeDefinition("CREATE TABLE x (id int, note string COMMENT 'broken) ENGINE=OLAP"));
        assertNull(OdsDdl.safeDefinition("CREATE VIEW x AS SELECT 1"));
    }
}
