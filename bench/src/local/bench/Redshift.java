package local.bench;

import org.jkiss.dbeaver.ext.adbc.model.*;
import org.jkiss.dbeaver.model.exec.*;
import org.jkiss.dbeaver.model.sql.SQLDialect;

import java.util.concurrent.atomic.AtomicBoolean;

import static local.bench.Concurrency.*;

/**
 * Usage: Redshift driverLibrary uri. Checks the plugin with the Redshift ADBC driver. The URI needs the login, or AWS
 * credentials that the driver finds itself. Creates nothing. Exits with status 1 if any check fails.
 */
public class Redshift {

    static final String NUMBERS = MySql.NUMBERS;
    static final String SMALL = "SELECT i, 'row ' || i, current_date FROM " + NUMBERS + " ORDER BY i LIMIT 5000";
    static final String SLOW_QUERY = "SELECT count(*) FROM " + NUMBERS + ", " + NUMBERS.replace(") n", ") m") + " WHERE n.i::bigint * m.i % 7 = 3";

    public static void main(String[] args) throws Exception {
        AdbcDataSource ds = DBeaverHarness.open(DBeaverHarness.params(args[0], null, "uri"), args[1]);
        System.out.println(ds.getInfo().getDatabaseProductName() + " " + ds.getInfo().getDatabaseProductVersion());
        check("names and strings", () -> strings(ds));
        check("tables and columns", () -> objects(ds));
        check("overlapping results keep their own rows", () -> overlap(ds, "SELECT %si, repeat('x', 200) FROM " + NUMBERS + " ORDER BY i"));
        check("two SQL editors", () -> together(() -> query(ds, SMALL, 5000), () -> query(ds, SMALL, 5000)));
        check("row limits", () -> limits(ds));
        check("types look as in Redshift", () -> types(ds));
        check("empty results", () -> query(ds, "SELECT i FROM " + NUMBERS + " WHERE i < 0", 0));
        check("query after an error", () -> {
            try {
                query(ds, "SELECT nothing", 0);
                throw new IllegalStateException("no error");
            } catch (DBCException ex) {
                System.out.println("  " + message(ex));
            }
            query(ds, SMALL, 5000);
        });
        check("cancel a running query", () -> limited(() -> cancel(ds)));
        ds.close();
        System.exit(failed ? 1 : 0);
    }

    static void strings(AdbcDataSource ds) throws Exception {
        SQLDialect dialect = ds.getSQLDialect();
        MySql.expect("\"a\"\"b\"", dialect.getQuotedIdentifier("a\"b", true, true));
        try (DBCSession session = session(ds, DBeaverHarness.MONITOR)) {
            for (String text : new String[]{"it's", "a\\b", "\\'", "'", "\"x\"", "\u00f1and\u00fa \ud83e\udd86", "50%_"}) {
                try (DBCStatement st = execute(session, "SELECT " + dialect.getQuotedString(text)); DBCResultSet rs = st.openResultSet()) {
                    rs.nextRow();
                    MySql.expect(text, String.valueOf(rs.getAttributeValue(0)));
                }
            }
        }
    }

    static void objects(AdbcDataSource ds) throws Exception {
        long start = System.nanoTime();
        AdbcTable first = null;
        for (AdbcCatalog catalog : ds.getCatalogs(DBeaverHarness.MONITOR)) {
            for (AdbcSchema schema : catalog.getSchemas(DBeaverHarness.MONITOR)) {
                var tables = schema.getTables(DBeaverHarness.MONITOR);
                System.out.println("  " + catalog.getName() + "." + schema.getName() + ": " + tables.size());
                if (first == null && !tables.isEmpty()) first = tables.get(0);
            }
        }
        System.out.printf("  listed in %.1f s%n", (System.nanoTime() - start) / 1e9);
        if (first == null) throw new IllegalStateException("no tables");
        for (AdbcTableColumn column : first.getAttributes(DBeaverHarness.MONITOR)) {
            System.out.println("  " + first.getName() + "." + column.getName() + " " + column.getTypeName());
        }
    }

    static void limits(AdbcDataSource ds) throws Exception {
        try (DBCSession session = session(ds, DBeaverHarness.MONITOR)) {
            String rows = "SELECT i FROM " + NUMBERS;
            long start = System.nanoTime();
            Postgres.expectRows(session, "SELECT n.i, repeat('x', 300) FROM " + NUMBERS + ", " + MySql.DIGITS + " y", 0, 200, 200, null);
            System.out.println("  first 200 of 3M rows: " + (System.nanoTime() - start) / 1000000 + " ms");
            Postgres.expectRows(session, rows + " ORDER BY i DESC", 0, 200, 200, 300000);
            Postgres.expectRows(session, rows + " ORDER BY i", 200, 200, 200, 201);
            Postgres.expectRows(session, rows + " ORDER BY i LIMIT 5 OFFSET 3;", 0, 200, 5, 4);
            Postgres.expectRows(session, rows + " ORDER BY i -- last", 0, 200, 200, 1);
            Postgres.expectRows(session, "SELECT 1 AS a, 2 AS a", 0, 200, 1, 1);
            Postgres.expectRows(session, rows + " WHERE i < 150 UNION ALL " + rows + " WHERE i < 150", 0, 200, 200, null);
            Postgres.expectRows(session, "WITH t AS (SELECT 7 AS i) SELECT i FROM t", 0, 200, 1, 7);
        }
    }

    static void types(AdbcDataSource ds) throws Exception {
        String[][] types = {
            {"DECIMAL(5,2)", "-999.99", "999.99", "0", "-0.01"}, {"DECIMAL(10,2)", "-12345678.90", "99999999.99"},
            {"DECIMAL(18,6)", "-999999999999.999999", "1"}, {"DECIMAL(38,10)", "-1234567890123456789012345678.0123456789", "1"},
            {"SMALLINT", "-32768", "32767"}, {"INTEGER", "-2147483648", "2147483647"},
            {"BIGINT", "-9223372036854775808", "9223372036854775807"}, {"DOUBLE PRECISION", "-0.5", "0.25"}, {"REAL", "1.5", "-0.25"},
            {"DATE", "0001-01-01", "2024-02-29", "9999-12-31"}, {"TIME", "00:00:00", "23:59:59.123456"},
            {"TIMESTAMP", "0001-01-01 00:00:00", "1969-12-31 23:59:59.999999", "2024-02-29 13:45:30.123456"},
            {"TIMESTAMPTZ", "1969-12-31 23:59:59.999999+00", "2024-02-29 13:45:30.123456+00"}, {"VARCHAR(100)", "", "\u00f1and\u00fa \ud83e\udd86"},
        };
        int values = 0;
        try (DBCSession session = session(ds, DBeaverHarness.MONITOR)) {
            for (String[] type : types) {
                StringBuilder rows = new StringBuilder("SELECT CAST(NULL AS VARCHAR(100)) AS s");
                for (int i = 1; i < type.length; i++) rows.append(" UNION ALL SELECT '").append(type[i]).append("'");
                String text = type[0].equals("TIMESTAMPTZ") ? "v AT TIME ZONE 'UTC'" : "v";
                values += MySql.same(session, type[0], "SELECT v, CAST(" + text + " AS VARCHAR) FROM (SELECT CAST(s AS " + type[0] + ") AS v FROM (" + rows + ") t) u");
            }
            // No common text form to compare with: shown for a person to check
            for (String value : new String[]{"true", "NULL", "INTERVAL '1-2' YEAR TO MONTH", "INTERVAL '1 02:03:04.5' DAY TO SECOND", "'01:02:03+02'::timetz",
                "json_parse('{\"a\": [1, 2]}')", "to_varbyte('00FF', 'hex')", "ST_Point(1, 2)", "getdate()"}) {
                try (DBCStatement st = execute(session, "SELECT " + value + " AS v"); DBCResultSet rs = st.openResultSet()) {
                    rs.nextRow();
                    System.out.println("  " + value + " -> " + rs.getMeta().getAttributes().get(0).getTypeName() + " " + rs.getAttributeValue(0));
                } catch (Exception ex) {
                    System.out.println("  " + value + " -> error: " + message(ex));
                }
            }
        }
        System.out.println("  " + values + " values of " + types.length + " types");
    }

    static void cancel(AdbcDataSource ds) throws Exception {
        try (DBCSession session = session(ds, DBeaverHarness.MONITOR)) {
            DBCStatement st = session.prepareStatement(DBCStatementType.QUERY, SLOW_QUERY, false, false, false);
            AtomicBoolean ended = new AtomicBoolean();
            var running = POOL.submit(() -> {
                try {
                    st.executeStatement();
                    try (DBCResultSet rs = st.openResultSet()) {
                        return rs.nextRow() ? "finished" : "ended without rows";
                    }
                } catch (DBCException ex) {
                    return message(ex);
                } finally {
                    ended.set(true);
                }
            });
            Thread.sleep(3000);
            if (ended.get()) throw new IllegalStateException("ended before the cancel: " + running.get());
            long start = System.nanoTime();
            st.cancelBlock(DBeaverHarness.MONITOR, null);
            String outcome = running.get();
            System.out.printf("  %s after %.1f s%n", outcome, (System.nanoTime() - start) / 1e9);
            if (outcome.equals("finished") || outcome.equals("ended without rows")) throw new IllegalStateException("not cancelled");
            st.close();
        }
        query(ds, SMALL, 5000);
    }
}
