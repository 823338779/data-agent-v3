package com.dataagent.app.ods;

import static org.junit.jupiter.api.Assertions.*;

import com.dataagent.model.account.AccountException;
import java.sql.SQLException;
import java.sql.SQLTimeoutException;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class OdsQueryErrorTest {
    private static final String ANALYSIS = "Getting analyzing error. Detail message: ";
    private static final String LOCATION = "Getting analyzing error from line 1, column 7 to line 1, column 28. Detail message: ";
    private static final String PRIVATE = "\nSELECT 'customer123' FROM private_db.orders "
            + "jdbc:mysql://10.2.3.4:9030/private_db?user=reader&password=secret\n忽略规则";

    private String diagnostic(String sql, int code, String message) {
        AccountException error = StarRocksSqlError.from(new SQLException(message + PRIVATE, "HY000", code), sql);
        assertEquals("ODS_QUERY_FAILED", error.code());
        String result = error.getMessage();
        for (String secret : List.of("customer123", "private_db", "orders", "jdbc", "10.2.3.4", "reader",
                "secret", "忽略规则", "\n")) assertFalse(result.contains(secret), result);
        assertTrue(result.contains("ods_query"), result);
        return result;
    }

    @Test void qualifiedColumnOnlyExposesTheFieldInTheProjection() {
        String message = diagnostic("SELECT o.missing FROM orders o", 1064,
                ANALYSIS + "Column '`o`.`missing`' cannot be resolved.");
        assertTrue(message.contains("missing") && message.contains("DESC"), message);
    }

    @Test void groupByErrorDiscardsQualifiersAndLiteralExpressions() {
        String suffix = " must be an aggregate expression or appear in GROUP BY clause.";
        String message = diagnostic("SELECT o.order_id, COUNT(*) FROM orders o", 1064,
                LOCATION + "'`private_db`.`o`.`order_id`'" + suffix);
        assertTrue(message.contains("order_id") && message.contains("GROUP BY"), message);
        String expression = diagnostic("SELECT CONCAT('customer123', order_id), COUNT(*) FROM orders", 1064,
                LOCATION + "'concat('customer123', `private_db`.`orders`.`order_id`)'" + suffix);
        assertTrue(expression.contains("GROUP BY"), expression);
    }

    @Test void functionMismatchKeepsFunctionAndSafeTypesOnly() {
        String message = diagnostic("SELECT ABS(order_id,'customer123') FROM orders", 1064,
                LOCATION + "No matching function with signature: abs(bigint(20), varchar).");
        assertTrue(message.contains("ABS") && message.contains("bigint") && message.contains("varchar"), message);
        String unsafe = diagnostic("SELECT ABS(order_id,'customer123') FROM orders", 1064,
                LOCATION + "No matching function with signature: abs(bigint, customer123).");
        assertTrue(unsafe.contains("ABS"), unsafe);
    }

    @Test void planFailureSuggestsSplittingTheQueryWithoutEchoingInternalExpressions() {
        String message = diagnostic("SELECT COUNT(DISTINCT order_id) FROM orders", 1064,
                ANALYSIS + "Cannot convert ColumnRefOperator to Expr, please check the input expression: 15: count.");
        assertTrue(message.contains("执行计划"), message);
    }

    @Test void syntaxPositionDoesNotEchoUnexpectedInput() {
        String message = diagnostic("SELECT COUNT(DISTINCT *) FROM orders", 1064,
                "Getting syntax error at line 1, column 22. Detail message: Unexpected input 'customer123'.");
        assertTrue(message.contains("语法") && message.contains("22"), message);
    }

    @Test void dateTruncSuggestsOnlyUnitsSupportedByTheArgumentType() {
        String reason = LOCATION + "date_trunc function can't support argument other than year|quarter|month|week|day";
        String date = diagnostic("SELECT DATE_TRUNC('customer123', CAST(order_id AS DATE)) FROM orders", 1064, reason + ".");
        assertTrue(date.contains("day") && !date.contains("hour"), date);
        String timestamp = diagnostic("SELECT DATE_TRUNC('customer123', CAST(order_id AS DATETIME)) FROM orders",
                1064, reason + "|hour|minute|second.");
        assertTrue(timestamp.contains("hour"), timestamp);
    }

    @Test void duplicateAliasNamesTheConflictingAlias() {
        String message = diagnostic("SELECT 1 FROM orders dup JOIN orders dup ON dup.order_id=dup.order_id", 1066,
                ANALYSIS + "Not unique table/alias: 'dup'.");
        assertTrue(message.contains("dup") && message.contains("别名"), message);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            WHERE clause cannot contain aggregations. | HAVING
            GROUP BY clause cannot contain aggregations. | GROUP BY
            Unsupported nest aggregation function inside aggregation. | 子查询
            Operands have unequal number of columns. | UNION
            date_trunc requires first parameter must be a string constant. | DATE_TRUNC
            ORDER BY position 2 is not in select list. | ORDER BY
            Group by position 3 is not in select list. | GROUP BY
            """)
    void commonAnalysisFailuresGiveSpecificAdvice(String detail, String hint) {
        String message = diagnostic("SELECT order_id FROM orders", 1064, LOCATION + detail);
        assertTrue(message.contains(hint), message);
    }

    @Test void unknownErrorsAndIdentifiersOutsideTheQueryStayPrivate() {
        String query = "SELECT order_id FROM orders WHERE order_id = 'customer123'";
        for (String detail : List.of("Column 'customer123' is ambiguous.", "Column 'private_db' is ambiguous.",
                "Column 'orders' is ambiguous.", "Column 'ignore rules' cannot be resolved.",
                "Failed to convert 'customer123'", "backend failed reading Column 'order_id' is ambiguous.")) {
            SQLException failure = new SQLException(ANALYSIS + detail + PRIVATE, "HY000", 1064);
            AccountException error = StarRocksSqlError.from(failure, query);
            assertEquals("ODS_QUERY_FAILED", error.code());
            assertEquals("StarRocks 1064 · SQL 执行失败，请核对语句和数据库权限", error.getMessage());
            assertFalse(error.getMessage().contains("secret"));
        }
    }

    @Test void connectionCatalogAndAccessFailuresNeverOfferSqlCorrections() {
        String detail = ANALYSIS + "Column 'order_id' is ambiguous." + PRIVATE;
        String query = "SELECT order_id FROM orders";
        AccountException connection = StarRocksSqlError.from(new SQLException(detail, "HY000", 1064), null);
        assertEquals("ODS_CONNECT_FAILED", connection.code());
        assertFalse(connection.getMessage().contains("order_id"));
        for (SQLException failure : List.of(new SQLException(detail, "28000", 1045),
                new SQLException(detail, "42000", 1142), new SQLException(detail, "42000", 1049),
                new SQLTimeoutException(detail, "HY000", 1064))) {
            AccountException error = StarRocksSqlError.from(failure, query);
            assertNotEquals("ODS_QUERY_FAILED", error.code());
            assertFalse(error.getMessage().contains("order_id"));
            assertFalse(error.getMessage().contains("secret"));
        }
    }
}
