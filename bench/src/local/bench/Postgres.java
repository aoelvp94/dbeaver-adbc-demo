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
