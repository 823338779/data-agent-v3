package com.dataagent.tool.ods;

import static org.junit.jupiter.api.Assertions.*;

import com.dataagent.model.ods.OdsPreparedSql;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class OdsSqlPolicyTest {
    private final OdsSqlPolicy policy = new OdsSqlPolicy();
    private final List<String> physicalReads = new ArrayList<>();

    private OdsPreparedSql prepare(String sql) {
        return policy.prepare("ods_shop", sql, 100, name -> {
            physicalReads.add(name);
            return name;
        });
    }

    @Test void scopesCteAndNestedReads() {
        OdsPreparedSql cte = prepare("WITH orders AS (SELECT order_id FROM ods_shop.orders) SELECT * FROM orders");
        assertEquals(List.of("orders"), physicalReads);
        assertTrue(cte.sql().contains("FROM `ods_shop`.`orders`"));
        assertTrue(cte.sql().endsWith("FROM `orders` LIMIT 101"));
        physicalReads.clear();
        for (String sql : List.of(
                "WITH orders AS (SELECT * FROM other.orders) SELECT * FROM orders",
                "WITH orders AS (SELECT * FROM orders) SELECT * FROM orders WHERE EXISTS (SELECT 1 FROM other.orders)",
                "SELECT * FROM orders UNION ALL SELECT * FROM (SELECT * FROM `other`.`orders`) a",
                "SELECT (SELECT count(*) FROM other.orders) FROM orders",
                "SELECT * FROM orders JOIN other.orders b ON b.id=orders.id",
                "SELECT * FROM orders WHERE id IN (SELECT id FROM external.ods_shop.orders)",
                "SELECT * FROM information_schema.tables", "SELECT * FROM def.other.orders",
                "SELECT other.orders.id FROM orders")) {
            assertEquals("ODS_SCHEMA_DENIED", assertThrows(OdsException.class, () -> prepare(sql), sql).code(), sql);
            assertTrue(physicalReads.isEmpty());
        }
    }

    @Test void rejectsUnsupportedShapes() {
        for (String sql : List.of("", "DELETE FROM orders", "UPDATE orders SET id=1", "CREATE TABLE t AS SELECT 1",
                "SHOW TABLES", "SET query_timeout=99", "SELECT * FROM orders; SELECT 1", "SELECT 1;;",
                "SELECT 1 INTO OUTFILE 'x'", "SELECT * FROM orders FOR UPDATE", "SELECT @v",
                "SELECT @@version", "SELECT SLEEP(5)", "SELECT some_udf(id) FROM orders",
                "SELECT other.sum(id) FROM orders", "SELECT * FROM files('path'='anything')",
                "SELECT /*+ SET_VAR(query_timeout=200) */ 1", "SELECT 1 /*! UNION SELECT 2 */",
                "WITH RECURSIVE a AS (SELECT 1) SELECT * FROM a", "SELECT * FROM orders LIMIT ?",
                "SELECT * FROM orders INTERSECT SELECT * FROM orders", "SELECT SQL_CALC_FOUND_ROWS * FROM orders",
                "SELECT * FROM orders WHERE id IN (SELECT id FROM orders) INTO OUTFILE 'file'")) {
            assertThrows(OdsException.class, () -> prepare(sql), sql);
        }
        assertTrue(physicalReads.isEmpty());
        for (int limit : List.of(0, 501)) {
            assertThrows(OdsException.class, () -> policy.prepare("ods_shop", "SELECT 1", limit, name -> name));
        }
    }

    @Test void preservesSmallerLimitAndBindsValues() {
        OdsPreparedSql prepared = prepare("SELECT * FROM orders WHERE status='PAID' LIMIT 7 OFFSET 2;");
        assertEquals(List.of("PAID"), prepared.parameters());
        assertFalse(prepared.sql().contains("PAID"));
        assertTrue(prepared.sql().endsWith("LIMIT 7 OFFSET 2"));
        assertTrue(prepare("SELECT 1 LIMIT 2,1000").sql().endsWith("LIMIT 101 OFFSET 2"));
        assertEquals(List.of(";/*+ */", "it's"), prepare("SELECT ';/*+ */', 'it''s'").parameters());
        String exact = "SELECT '" + "中".repeat(10919) + "aa'";
        assertEquals(32768, exact.getBytes(java.nio.charset.StandardCharsets.UTF_8).length);
        assertDoesNotThrow(() -> prepare(exact));
        assertThrows(OdsException.class, () -> prepare(exact + " "));
    }

    @Test void joinsWindowsAndFunctions() {
        OdsPreparedSql output = prepare("""
                WITH a AS (SELECT order_id, SUM(amount) amount FROM `default_catalog`.`ods_shop`.`line-items`
                           GROUP BY order_id HAVING COUNT(*) > 0),
                     b AS (SELECT a.*, ROW_NUMBER() OVER(PARTITION BY order_id ORDER BY amount DESC) AS n FROM a)
                SELECT o.order_id, ROUND(COALESCE(b.amount, 0), 2) AS amount
                FROM orders o LEFT JOIN b ON o.order_id=b.order_id
                WHERE b.n IS NULL OR (b.n=1 AND o.order_id BETWEEN 1 AND 3)
                UNION ALL SELECT order_id, NULL FROM orders WHERE order_id IN (4, 5) ORDER BY order_id
                """);
        assertEquals(List.of("line-items", "orders"), physicalReads);
        assertTrue(output.sql().contains("LEFT JOIN"));
        assertTrue(output.sql().endsWith("LIMIT 101"));
        prepare("SELECT count(DISTINCT id), max(a), min(b), avg(c), CASE WHEN id<>1 THEN 2 ELSE 3 END FROM orders");
        prepare("SELECT date_trunc('day', dt), date(dt), CAST(x AS DECIMAL(18,2)), LOWER(upper(x)), length(x), "
                + "NULLIF(id,1), RANK() OVER (ORDER BY id) FROM orders");
        prepare("SELECT * FROM (SELECT * FROM orders LIMIT 2) x WHERE EXISTS (SELECT 1 FROM orders o WHERE o.id=x.id)");
    }
}
