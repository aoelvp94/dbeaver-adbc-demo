package local.bench;

import org.jkiss.dbeaver.ext.adbc.model.*;
import org.jkiss.dbeaver.model.exec.*;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static local.bench.Concurrency.*;

/**
 * Usage: Postgres driverLibrary uri. Checks the plugin with the PostgreSQL ADBC driver, which streams one result at a
 * time per connection unless told otherwise. Exits with status 1 if any check fails. Creates no objects in the database.
 */
public class Postgres {

    static final String ROWS_QUERY = "SELECT i FROM generate_series(1, 300000) t(i)";
    static final String SMALL_QUERY = "SELECT i, 'row ' || i, now() FROM generate_series(1, 5000) t(i)";

    public static void main(String[] args) throws Exception {
        String lib = args[0], uri = args[1];

        check("overlapping results keep their own rows", () -> {
            try (Source s = open(lib, uri)) {
                // Wide rows, so that the result does not fit in the first batch
                overlap(s.ds(), "SELECT %si, repeat('x', 200) FROM generate_series(1, 300000) t(i)");
            }
        });
        race("query while metadata loads", 3, () -> {
            try (Source s = open(lib, uri)) {
                together(() -> query(s.ds(), SMALL_QUERY, 5000), () -> readMetadata(s.ds()));
            }
        });
        try (Source s = open(lib, uri)) {
            race("two SQL editors", 3, () -> together(() -> query(s.ds(), SMALL_QUERY, 5000), () -> query(s.ds(), ROWS_QUERY, 300000)));
        }
        for (String sql : new String[]{"SHOW server_version", "EXPLAIN SELECT 1"}) {
            check(sql, () -> {
                try (Source s = open(lib, uri)) {
                    query(s.ds(), sql, 1);
                }
            });
        }
        check("row limits", () -> {
            try (Source s = open(lib, uri)) {
                limits(s.ds());
            }
        });
        check("query after an error", () -> {
            try (Source s = open(lib, uri)) {
                try {
                    query(s.ds(), "SELECT 1 / (i - 4000) FROM generate_series(1, 5000) t(i)", 0);
                    throw new IllegalStateException("no error");
                } catch (DBCException ex) {
                    System.out.println("  " + message(ex));
                }
                query(s.ds(), SMALL_QUERY, 5000);
            }
        });
        check("cancel a running query", () -> limited(() -> cancel(lib, uri)));
        System.exit(failed ? 1 : 0);
    }

    /** DBeaver sets a limit on every query that may return rows. It must hold, and must not change what a query does. */
    static void limits(AdbcDataSource ds) throws Exception {
        try (DBCSession session = session(ds, DBeaverHarness.MONITOR)) {
            // Takes seconds if all rows are read
            long start = System.nanoTime();
            expectRows(session, "SELECT a.i, repeat('x', 200) FROM generate_series(1, 2000) a(i), generate_series(1, 1000) b(i)",
                0, 200, 200, 1);
            System.out.println("  first 200 of 2M rows: " + (System.nanoTime() - start) / 1000000 + " ms");

            expectRows(session, ROWS_QUERY + " ORDER BY i DESC", 0, 200, 200, 300000);
            expectRows(session, ROWS_QUERY + " ORDER BY i", 200, 200, 200, 201);
            expectRows(session, ROWS_QUERY + " ORDER BY i LIMIT 5 OFFSET 3;\n", 0, 200, 5, 4);
            expectRows(session, "-- first\n/* second * */ select 1 -- last", 0, 200, 1, 1);
            expectRows(session, "SELECT 1 AS a, 2 AS a", 0, 200, 1, 1);
            expectRows(session, "WITH t AS (SELECT 7 AS i) SELECT i FROM t", 0, 200, 1, 7);
            expectRows(session, "VALUES (3), (4)", 0, 1, 1, 3);
            expectRows(session, "SELECT 1, ';', 'delete'", 0, 200, 1, 1);
            expectRows(session, "SHOW server_version", 0, 200, 1, null);

            execute(session, "CREATE TEMP TABLE bench_limit(i int)").close();
            expectRows(session, "INSERT INTO bench_limit SELECT generate_series(1, 500) RETURNING i", 0, 200, 200, 1);
            expectRows(session, "WITH d AS (DELETE FROM bench_limit WHERE i > 400 RETURNING i) SELECT count(*) FROM d", 0, 200, 1, 100);
            expectRows(session, "SELECT count(*) FROM bench_limit", 0, 200, 1, 400);
            expectRows(session, "SELECT i INTO TEMP bench_into FROM bench_limit", 0, 200, 0, null);
            expectRows(session, "SELECT count(*) FROM bench_into", 0, 200, 1, 400);
        }
    }

    static void expectRows(DBCSession session, String sql, long offset, long limit, int rows, Integer first) throws Exception {
        DBCStatement st = session.prepareStatement(DBCStatementType.QUERY, sql, false, false, false);
        st.setLimit(offset, limit);
        try {
            st.executeStatement();
            int n = 0;
            try (DBCResultSet rs = st.openResultSet()) {
                while (rs != null && rs.nextRow()) {
                    if (n++ == 0 && first != null && ((Number) rs.getAttributeValue(0)).intValue() != first) {
                        throw new IllegalStateException("first value " + rs.getAttributeValue(0) + " instead of " + first + ": " + sql);
                    }
                }
            }
            if (n != rows) throw new IllegalStateException(n + " rows instead of " + rows + ": " + sql);
        } catch (DBCException ex) {
            throw new IllegalStateException(message(ex) + ": " + sql);
        } finally {
            st.close();
        }
    }

    static Source open(String lib, String uri) throws Exception {
        return new Source(DBeaverHarness.open(DBeaverHarness.params(lib, null, "uri"), uri));
    }

    static void readMetadata(AdbcDataSource ds) throws Exception {
        for (AdbcCatalog c : ds.getCatalogs(DBeaverHarness.MONITOR)) {
            for (AdbcSchema s : c.getSchemas(DBeaverHarness.MONITOR)) {
                for (AdbcTable t : s.getTables(DBeaverHarness.MONITOR)) {
                    t.getAttributes(DBeaverHarness.MONITOR);
                }
            }
        }
    }

    static void cancel(String lib, String uri) throws Exception {
        AtomicBoolean cancelled = new AtomicBoolean();
        try (Source s = open(lib, uri); DBCSession session = session(s.ds(), monitor(cancelled))) {
            Future<?> run = POOL.submit(() -> {
                DBCStatement st = execute(session, "SELECT pg_sleep(60)");
                try (DBCResultSet rs = st.openResultSet()) {
                    return rs.nextRow();
                } finally {
                    st.close();
                }
            });
            Thread.sleep(700);
            cancelled.set(true);
            ((AdbcSession) session).cancelBlock(DBeaverHarness.MONITOR, null);
            try {
                run.get(5, TimeUnit.SECONDS);
                throw new IllegalStateException("the query finished");
            } catch (ExecutionException ex) {
                System.out.println("  " + message(ex));
            }
            query(s.ds(), SMALL_QUERY, 5000);
        }
    }
}
