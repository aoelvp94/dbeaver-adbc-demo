package local.bench;

import org.jkiss.dbeaver.ext.adbc.model.*;
import org.jkiss.dbeaver.model.exec.*;
import org.jkiss.dbeaver.model.sql.SQLDialect;

import java.math.BigDecimal;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static local.bench.Concurrency.*;

/**
 * Usage: MySql driverLibrary uri. Checks the plugin with the MySQL ADBC driver, which streams one result at a time per
 * connection. Exits with status 1 if any check fails. Creates only temporary tables, so the URI needs a database.
 */
public class MySql {

    /** One row per digit. */
    static final String DIGITS = "(SELECT 0 d UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4"
        + " UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9)";
    /** 300000 rows, in order. */
    static final String NUMBERS = "(SELECT 1 + a.d + 10*b.d + 100*c.d + 1000*e.d + 10000*f.d + 100000*g.d AS i FROM " + DIGITS + " a, " + DIGITS
        + " b, " + DIGITS + " c, " + DIGITS + " e, " + DIGITS + " f, " + DIGITS + " g WHERE g.d < 3) n";
    static final String SLOW_QUERY = "SELECT count(*) FROM " + NUMBERS + ", " + NUMBERS.replace(") n", ") m") + " WHERE n.i * m.i % 7 = 3.5";

    public static void main(String[] args) throws Exception {
        String lib = args[0], uri = args[1];
        String small = "SELECT i, concat('row ', i), now() FROM " + NUMBERS + " LIMIT 5000";

        check("overlapping results keep their own rows", () -> {
            try (Source s = open(lib, uri)) {
                overlap(s.ds(), "SELECT %si, repeat('x', 200) FROM " + NUMBERS + " ORDER BY n.i");
            }
        });
        check("a result stays complete while metadata loads", () -> {
            try (Source s = open(lib, uri)) {
                metadataDuringResult(s.ds());
            }
        });
        race("a result read in one thread while others start work", 3, () -> {
            try (Source s = open(lib, uri)) {
                together(() -> values(s.ds()), () -> {
                    query(s.ds(), small, 5000);
                    s.ds().getCatalogs(DBeaverHarness.MONITOR);
                });
            }
        });
        try (Source s = open(lib, uri)) {
            race("two SQL editors", 3, () -> together(() -> query(s.ds(), small, 5000), () -> query(s.ds(), small, 5000)));
        }
        check("row limits", () -> {
            try (Source s = open(lib, uri)) {
                limits(s.ds());
            }
        });
        check("closing a large result early does not read the rest", () -> {
            try (Source s = open(lib, uri)) {
                closeEarly(s.ds());
            }
        });
        check("types look as in MySQL", () -> {
            try (Source s = open(lib, uri)) {
                types(s.ds());
            }
        });
        check("query after an error", () -> {
            try (Source s = open(lib, uri)) {
                try {
                    query(s.ds(), "SELECT nothing", 0);
                    throw new IllegalStateException("no error");
                } catch (DBCException ex) {
                    System.out.println("  " + message(ex));
                }
                query(s.ds(), small, 5000);
            }
        });
        check("cancel a running query", () -> limited(() -> cancel(lib, uri, small)));
        check("names, strings and product", () -> {
            try (Source s = open(lib, uri)) {
                SQLDialect dialect = s.ds().getSQLDialect();
                expect("`a``b\"c`", dialect.getQuotedIdentifier("a`b\"c", true, true));
                expect("a`b", dialect.getUnquotedIdentifier("`a``b`", true));
                expect("'it''s \\\\'", dialect.getQuotedString("it's \\"));
                expect(uri.startsWith("mariadb:") ? "MariaDB" : "MySQL", s.ds().getInfo().getDatabaseProductName());
                System.out.println("  " + s.ds().getInfo().getDatabaseProductVersion());
            }
        });
        check("disconnect while a result is read", () -> closeWhileReading(() -> open(lib, uri).ds(),
            "SELECT i, repeat('x', 200) FROM " + NUMBERS, 300000, 20));
        System.exit(failed ? 1 : 0);
    }

    static void expect(Object expected, Object actual) {
        if (!expected.equals(actual)) throw new IllegalStateException(actual + " instead of " + expected);
    }

    static Source open(String lib, String uri) throws Exception {
        return Postgres.open(lib, uri);
    }

    static void metadataDuringResult(AdbcDataSource ds) throws Exception {
        try (DBCSession session = session(ds, DBeaverHarness.MONITOR)) {
            DBCStatement st = execute(session, "SELECT i FROM " + NUMBERS + " ORDER BY i");
            try (DBCResultSet rs = st.openResultSet()) {
                int row = 0;
                while (rs.nextRow()) {
                    if (row == 10) Postgres.readMetadata(ds);
                    expect((long) ++row, ((Number) rs.getAttributeValue(0)).longValue());
                }
                expect(300000, row);
            }
            st.close();
        }
    }

    /** Checks every value while another thread may move the batches. */
    static void values(AdbcDataSource ds) throws Exception {
        try (DBCSession session = session(ds, DBeaverHarness.MONITOR)) {
            DBCStatement st = execute(session, "SELECT i, concat('v', i), i / 4, IF(i % 3 = 0, NULL, i), "
                + "IF(i % 5 = 0, NULL, CAST(-i / 100 AS DECIMAL(9,2))), CAST(-i / 100 AS DECIMAL(18,2)) FROM " + NUMBERS + " ORDER BY i LIMIT 50000");
            try (DBCResultSet rs = st.openResultSet()) {
                int row = 0;
                while (rs.nextRow()) {
                    row++;
                    expect("v" + row, rs.getAttributeValue(1));
                    expect(0, ((BigDecimal) rs.getAttributeValue(2)).compareTo(BigDecimal.valueOf(row).divide(BigDecimal.valueOf(4))));
                    expect(row % 3 == 0, rs.getAttributeValue(3) == null);
                    expect((long) row, ((Number) rs.getAttributeValue(0)).longValue());
                    expect(row % 5 == 0 ? "null" : BigDecimal.valueOf(-row, 2).toString(), String.valueOf(rs.getAttributeValue(4))); // 4 bytes
                    expect(BigDecimal.valueOf(-row, 2), rs.getAttributeValue(5)); // 8 bytes
                }
                expect(50000, row);
            }
            st.close();
        }
    }

    static void limits(AdbcDataSource ds) throws Exception {
        try (DBCSession session = session(ds, DBeaverHarness.MONITOR)) {
            String rows = "SELECT i FROM " + NUMBERS;
            Postgres.expectRows(session, rows + " ORDER BY i DESC", 0, 200, 200, 300000);
            Postgres.expectRows(session, rows + " ORDER BY i", 200, 200, 200, 201);
            Postgres.expectRows(session, rows + " ORDER BY i LIMIT 5 OFFSET 3", 0, 200, 5, 4);
            Postgres.expectRows(session, rows + " ORDER BY i LIMIT 3000", 0, 200, 200, 1);
            Postgres.expectRows(session, "SELECT n.*, n.* FROM " + NUMBERS + " ORDER BY i", 0, 200, 200, 1);
            Postgres.expectRows(session, "SELECT count(*) FROM " + NUMBERS, 0, 200, 1, 300000);
            Postgres.expectRows(session, rows + " WHERE i < 150 UNION ALL " + rows + " WHERE i < 150", 0, 200, 200, null);
            Postgres.expectRows(session, "WITH t AS (SELECT 7 AS i) SELECT i FROM t", 0, 200, 1, 7);
            Postgres.expectRows(session, "SHOW VARIABLES LIKE 'version'", 0, 200, 1, null);
            Postgres.expectRows(session, "EXPLAIN SELECT 1", 0, 200, 1, 1);

            // The limit must not change what a statement writes, nor stay for queries without one
            Postgres.expectRows(session, "CREATE TEMPORARY TABLE bench_limit AS " + rows + " WHERE i <= 500", 0, 200, 0, null);
            Postgres.expectRows(session, "SELECT count(*) FROM bench_limit", 0, 200, 1, 500);
            Postgres.expectRows(session, "INSERT INTO bench_limit " + rows + " WHERE i <= 500", 0, 200, 0, null);
            Postgres.expectRows(session, "SELECT count(*) FROM bench_limit", 0, 200, 1, 1000);
            Postgres.expectRows(session, "DELETE FROM bench_limit WHERE i > 100", 0, 200, 0, null);
            Postgres.expectRows(session, "SELECT * FROM bench_limit", 0, 0, 200, null);
            Postgres.expectRows(session, rows, 0, 200, 200, null);
            Postgres.expectRows(session, rows, 0, 0, 300000, null);
        }
    }

    static void closeEarly(AdbcDataSource ds) throws Exception {
        try (DBCSession session = session(ds, DBeaverHarness.MONITOR)) {
            DBCStatement st = execute(session, "SELECT n.i, repeat('x', 300) FROM " + NUMBERS + ", (SELECT d FROM " + DIGITS + " x) y");
            DBCResultSet rs = st.openResultSet();
            if (!rs.nextRow()) throw new IllegalStateException("no rows");
            long start = System.nanoTime();
            rs.close();
            st.close();
            long ms = (System.nanoTime() - start) / 1000000;
            System.out.println("  closed after 1 of 3M rows: " + ms + " ms");
            if (ms > 15000) throw new IllegalStateException("closing took " + ms + " ms");
            Postgres.expectRows(session, "SELECT 5", 0, 200, 1, 5);
        }
    }

    static void cancel(String lib, String uri, String small) throws Exception {
        AtomicBoolean cancelled = new AtomicBoolean();
        try (Source s = open(lib, uri); DBCSession session = session(s.ds(), monitor(cancelled))) {
            Future<?> run = POOL.submit(() -> {
                DBCStatement st = execute(session, SLOW_QUERY);
                try (DBCResultSet rs = st.openResultSet()) {
                    return rs.nextRow();
                } finally {
                    st.close();
                }
            });
            Thread.sleep(1500);
            if (run.isDone()) throw new IllegalStateException("the query did not run");
            cancelled.set(true);
            ((AdbcSession) session).cancelBlock(DBeaverHarness.MONITOR, null);
            try {
                run.get(5, TimeUnit.SECONDS);
                throw new IllegalStateException("the query finished");
            } catch (ExecutionException ex) {
                System.out.println("  " + message(ex));
            }
            query(s.ds(), small, 5000);
        }
    }

    /** Each value as the plugin shows it, against the server's own text for it. */
    static void types(AdbcDataSource ds) throws Exception {
        String[][] types = {
            {"DECIMAL(5,2)", "-999.99", "999.99", "0", "-0.01", "1.5"},
            {"DECIMAL(9,0)", "-999999999", "999999999", "7"},
            {"DECIMAL(10,2)", "-12345678.90", "99999999.99", "0", "-0.01"},
            {"DECIMAL(18,6)", "-999999999999.999999", "123456789012.000001", "1"},
            {"DECIMAL(19,4)", "-999999999999999.9999", "1"},
            {"DECIMAL(38,10)", "-1234567890123456789012345678.0123456789", "1"},
            {"DECIMAL(65,30)", "-12345678901234567890123456789012345.012345678901234567890123456789", "1"},
            {"TINYINT", "-128", "127"}, {"TINYINT UNSIGNED", "255", "0"}, {"SMALLINT UNSIGNED", "65535"}, {"MEDIUMINT", "-8388608"},
            {"INT UNSIGNED", "4294967295"}, {"BIGINT", "-9223372036854775808", "9223372036854775807"},
            {"BIGINT UNSIGNED", "18446744073709551615", "9223372036854775808", "0"}, {"DOUBLE", "-0.5", "0.25"}, {"FLOAT", "1.5", "-0.25"},
            {"DATE", "1000-01-01", "2024-02-29", "9999-12-31"}, {"DATETIME", "1000-01-01 00:00:00", "9999-12-31 23:59:59"},
            {"DATETIME(3)", "1969-12-31 23:59:59.999"}, {"DATETIME(6)", "1969-12-31 23:59:59.999999", "2024-02-29 13:45:30.123456"},
            {"TIMESTAMP(6)", "1970-01-01 00:00:01.000001", "2038-01-19 03:14:07.999999"},
            {"TIME", "00:00:00", "23:59:59"}, {"TIME(6)", "13:45:30.123456"}, {"YEAR", "1901", "2155"},
            {"CHAR(10)", "a", ""}, {"VARCHAR(50)", "it''s \\\\ \u00f1and\u00fa \ud83e\udd86", ""}, {"TEXT", "x"}, {"LONGTEXT", "x"},
            {"ENUM('chico','grande')", "grande"}, {"SET('a','b','c')", "a,c", ""}, {"JSON", "{\"a\": [1, 2]}", "null"},
        };
        int values = 0;
        try (DBCSession session = session(ds, DBeaverHarness.MONITOR)) {
            for (String[] type : types) {
                execute(session, "CREATE TEMPORARY TABLE bench_type (n INT AUTO_INCREMENT PRIMARY KEY, v " + type[0] + " NULL) CHARSET utf8mb4").close();
                for (int i = 1; i < type.length; i++) execute(session, "INSERT INTO bench_type (v) VALUES ('" + type[i] + "')").close();
                execute(session, "INSERT INTO bench_type (v) VALUES (NULL)").close();
                values += same(session, type[0], "SELECT v, CAST(v AS CHAR) FROM bench_type ORDER BY n");
                execute(session, "DROP TEMPORARY TABLE bench_type").close();
            }
            for (int bits : new int[]{1, 12, 63, 64}) {
                execute(session, "CREATE TEMPORARY TABLE bench_type (v BIT(" + bits + ") NULL)").close();
                execute(session, "INSERT INTO bench_type VALUES (0), (1), (~0 >> " + (64 - bits) + "), (NULL)").close();
                values += same(session, "BIT(" + bits + ")", "SELECT v, CAST(v + 0 AS CHAR) FROM bench_type");
                execute(session, "DROP TEMPORARY TABLE bench_type").close();
            }
            execute(session, "SET SESSION sql_mode = ''").close();
            execute(session, "CREATE TEMPORARY TABLE bench_type (v DATE, w DATETIME)").close();
            execute(session, "INSERT INTO bench_type VALUES ('2024-01-01', '2024-01-01'), ('0000-00-00', '0000-00-00')").close();
            values += same(session, "zero DATE", "SELECT v, CAST(NULLIF(v, 0) AS CHAR) FROM bench_type");
            values += same(session, "zero DATETIME", "SELECT w, CAST(NULLIF(w, 0) AS CHAR) FROM bench_type");
        }
        System.out.println("  " + values + " values of " + (types.length + 6) + " types");
    }

    static int same(DBCSession session, String type, String sql) throws Exception {
        DBCStatement st = session.prepareStatement(DBCStatementType.QUERY, sql, false, false, false);
        try {
            st.executeStatement();
            int n = 0;
            try (DBCResultSet rs = st.openResultSet()) {
                while (rs.nextRow()) {
                    n++;
                    Object value = rs.getAttributeValue(0), text = rs.getAttributeValue(1);
                    if (!Objects.equals(text(value), text(text))) {
                        throw new IllegalStateException(type + ": " + value + " instead of " + text);
                    }
                }
            }
            return n;
        } catch (DBCException ex) {
            throw new IllegalStateException(type + ": " + message(ex));
        } finally {
            st.close();
        }
    }

    /** Java and MySQL print the same dates and times differently: T or a space, seconds and zeros left out. */
    static String text(Object value) {
        if (value == null) return null;
        String text = value instanceof BigDecimal d ? d.toPlainString() : value.toString();
        if (!text.matches("(\\d{4}-\\d\\d-\\d\\d[T ])?\\d\\d:\\d\\d(:\\d\\d(\\.\\d+)?)?Z?")) return text;
        text = text.replace('T', ' ').replace("Z", "");
        if (text.matches("(.* )?\\d\\d:\\d\\d")) text += ":00";
        return text.contains(".") ? text.replaceAll("\\.?0+$", "") : text;
    }
}
