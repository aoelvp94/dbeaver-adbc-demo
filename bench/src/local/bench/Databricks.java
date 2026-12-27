package local.bench;

import org.jkiss.dbeaver.ext.adbc.model.*;
import org.jkiss.dbeaver.model.exec.*;
import org.jkiss.dbeaver.model.sql.SQLDialect;

import java.util.concurrent.atomic.AtomicBoolean;

import static local.bench.Concurrency.*;

/**
 * Usage: Databricks driverLibrary uri. Checks the plugin with the Databricks ADBC driver. Without a login in the URI, it
 * signs in with the browser. Reads the "samples" catalog and creates nothing. Exits with status 1 if any check fails.
 */
public class Databricks {

    static final String ROWS = "(SELECT id + 1 AS i FROM range(0, 300000, 1, 1))";
    static final String SMALL = "SELECT i, concat('row ', i), now() FROM " + ROWS + " LIMIT 5000";
    static final String SLOW_QUERY = "SELECT count(*) FROM range(3000000) a, range(3000000) b WHERE (a.id * b.id) % 7 = 3";

    public static void main(String[] args) throws Exception {
        // Two connections only: each one may ask the user to sign in
        AdbcDataSource ds = DBeaverHarness.open(DBeaverHarness.params(args[0], null, "uri"), args[1]);
        check("names, strings and product", () -> strings(ds));
        check("columns of a table", () -> columns(ds));
        check("overlapping results keep their own rows", () -> overlap(ds, "SELECT %si, repeat('x', 200) FROM " + ROWS + " ORDER BY i"));
        check("two SQL editors", () -> together(() -> query(ds, SMALL, 5000), () -> query(ds, SMALL, 5000)));
        check("types look as in Databricks", () -> types(ds));
        check("empty results", () -> query(ds, "SELECT * FROM samples.nyctaxi.trips WHERE false", 0));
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
        // databricks-sql-go completes only the first browser sign-in of a process
        check("connect again", () -> {
            AdbcDataSource second = DBeaverHarness.open(DBeaverHarness.params(args[0], null, "uri"), args[1]);
            query(second, SMALL, 5000);
            second.close();
        });
        System.exit(failed ? 1 : 0);
    }

    static void strings(AdbcDataSource ds) throws Exception {
        SQLDialect dialect = ds.getSQLDialect();
        MySql.expect("`a``b\"c`", dialect.getQuotedIdentifier("a`b\"c", true, true));
        try (DBCSession session = session(ds, DBeaverHarness.MONITOR)) {
            for (String text : new String[]{"it's", "a\\b", "\\'", "'", "\"x\"", "\u00f1and\u00fa \ud83e\udd86", "50%_"}) {
                try (DBCStatement st = execute(session, "SELECT " + dialect.getQuotedString(text)); DBCResultSet rs = st.openResultSet()) {
                    rs.nextRow();
                    MySql.expect(text, String.valueOf(rs.getAttributeValue(0)));
                }
            }
        }
        System.out.println("  " + ds.getInfo().getDatabaseProductName() + " " + ds.getInfo().getDatabaseProductVersion());
    }

    static void columns(AdbcDataSource ds) throws Exception {
        long start = System.nanoTime();
        AdbcCatalog samples = (AdbcCatalog) ds.getChild(DBeaverHarness.MONITOR, "samples");
        System.out.printf("  %d catalogs in %.1f s%n", ds.getCatalogs(DBeaverHarness.MONITOR).size(), (System.nanoTime() - start) / 1e9);
        AdbcSchema schema = (AdbcSchema) samples.getChild(DBeaverHarness.MONITOR, "nyctaxi");
        start = System.nanoTime();
        AdbcTable table = (AdbcTable) schema.getChild(DBeaverHarness.MONITOR, "trips");
        System.out.printf("  %d tables of a schema in %.1f s%n", schema.getTables(DBeaverHarness.MONITOR).size(), (System.nanoTime() - start) / 1e9);
        for (AdbcTableColumn column : table.getAttributes(DBeaverHarness.MONITOR)) {
            System.out.println("  " + column.getName() + " " + column.getTypeName() + (column.isRequired() ? " NOT NULL" : ""));
        }
        MySql.expect(6, table.getAttributes(DBeaverHarness.MONITOR).size());
    }

    static void types(AdbcDataSource ds) throws Exception {
        String[][] types = {
            {"DECIMAL(5,2)", "-999.99", "999.99", "0", "-0.01"}, {"DECIMAL(10,2)", "-12345678.90", "99999999.99"},
            {"DECIMAL(18,6)", "-999999999999.999999", "1"}, {"DECIMAL(38,10)", "-1234567890123456789012345678.0123456789", "1"},
            {"TINYINT", "-128", "127"}, {"SMALLINT", "-32768"}, {"INT", "-2147483648", "2147483647"},
            {"BIGINT", "-9223372036854775808", "9223372036854775807"}, {"DOUBLE", "-0.5", "0.25"}, {"FLOAT", "1.5", "-0.25"},
            {"BOOLEAN", "true", "false"}, {"DATE", "0001-01-01", "2024-02-29", "9999-12-31"},
            {"TIMESTAMP_NTZ", "0001-01-01 00:00:00", "1969-12-31 23:59:59.999999", "2024-02-29 13:45:30.123456", "9999-12-31 23:59:59"},
            {"TIMESTAMP", "1969-12-31 23:59:59.999999", "2024-02-29 13:45:30.123456"}, {"STRING", "", "\u00f1and\u00fa \ud83e\udd86"},
        };
        int values = 0;
        try (DBCSession session = session(ds, DBeaverHarness.MONITOR)) {
            for (String[] type : types) {
                StringBuilder rows = new StringBuilder("(CAST(NULL AS STRING))");
                for (int i = 1; i < type.length; i++) rows.append(", ('").append(type[i]).append("')");
                values += MySql.same(session, type[0], "SELECT v, CAST(v AS STRING) FROM (SELECT CAST(s AS " + type[0] + ") AS v FROM VALUES " + rows + " AS t(s))");
            }
            // No common text form to compare with: shown for a person to check
            for (String value : new String[]{"X'00FF'", "array(1, NULL, 3)", "map('a', 1.50, 'b', NULL)", "named_struct('a', 1, 'b', 'x')", "parse_json('{\"a\": [1, 2]}')",
                "INTERVAL '1-2' YEAR TO MONTH", "INTERVAL '1 02:03:04.5' DAY TO SECOND", "NULL"}) {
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
                        rs.nextRow();
                    }
                    return "finished";
                } catch (DBCException ex) {
                    return message(ex);
                } finally {
                    ended.set(true);
                }
            });
            Thread.sleep(5000);
            if (ended.get()) throw new IllegalStateException("ended before the cancel: " + running.get());
            long start = System.nanoTime();
            st.cancelBlock(DBeaverHarness.MONITOR, null);
            String outcome = running.get();
            System.out.printf("  %s after %.1f s%n", outcome, (System.nanoTime() - start) / 1e9);
            if (outcome.equals("finished")) throw new IllegalStateException("not cancelled");
            st.close();
        }
        query(ds, SMALL, 5000);
    }
}
