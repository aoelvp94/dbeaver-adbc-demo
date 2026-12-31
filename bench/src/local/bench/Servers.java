package local.bench;

import org.jkiss.dbeaver.ext.adbc.model.*;
import org.jkiss.dbeaver.model.exec.*;
import org.jkiss.dbeaver.model.sql.SQLDialect;

import java.util.Map;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static local.bench.Concurrency.*;

/**
 * Checks for ClickHouse, DataFusion, Trino, Spark, BigQuery, Snowflake and Flight SQL (GizmoSQL). Usage:
 * Servers clickhouse|datafusion|trino|spark|bigquery|snowflake|gizmosql driverLibrary uri
 * (an empty URI for DataFusion). The user name and password can be in DBUSER and DBPASS. Creates nothing in the database.
 * Exits with status 1 if any check fails.
 */
public class Servers {

    /**
     * @param rows a table with the numbers from 1 to %s in the column i
     * @param slow a query that runs for minutes
     * @param cancels false if the driver cannot cancel
     */
    record Database(String product, String rows, String slow, boolean cancels) {
    }

    static final Map<String, Database> DATABASES = Map.of(
        "clickhouse", new Database("ClickHouse", "(SELECT number + 1 AS i FROM numbers(%s))",
            "SELECT count() FROM numbers(3000000) a, numbers(300000) b WHERE (a.number * b.number) % 7 = 3", true),
        "bigquery", new Database("BigQuery", "(SELECT i FROM UNNEST(GENERATE_ARRAY(1, %s)) AS i)",
            "SELECT count(*) FROM UNNEST(GENERATE_ARRAY(1, 1000000)) AS a, UNNEST(GENERATE_ARRAY(1, 300000)) AS b WHERE MOD(a * b, 7) = 3", true),
        "snowflake", new Database("Snowflake", "(SELECT ROW_NUMBER() OVER (ORDER BY 1) AS i FROM TABLE(GENERATOR(ROWCOUNT => %s)))",
            "SELECT count(*) FROM (SELECT SEQ8() AS a FROM TABLE(GENERATOR(ROWCOUNT => 3000000))) x, (SELECT SEQ8() AS b FROM TABLE(GENERATOR(ROWCOUNT => 300000))) y WHERE MOD(x.a * y.b, 7) = 3", true),
        "gizmosql", new Database("gizmosql", "(SELECT range AS i FROM range(1, %s + 1))",
            "SELECT count(*) FROM range(3000000) a, range(300000) b WHERE (a.range * b.range) % 7 = 3", true),
        "datafusion", new Database("Apache DataFusion", "(SELECT value AS i FROM generate_series(1, %s))",
            "SELECT count(*) FROM generate_series(1, 3000000) a, generate_series(1, 300000) b WHERE (a.value * b.value) % 7 = 3", false),
        "trino", new Database("Trino", "(SELECT a.n * 1000 + b.n + 1 AS i FROM UNNEST(sequence(0, %s / 1000 - 1)) a(n) CROSS JOIN UNNEST(sequence(0, 999)) b(n))",
            "SELECT count(*) FROM UNNEST(sequence(1, 9999)) a(n), UNNEST(sequence(1, 9999)) b(n), UNNEST(sequence(1, 9999)) c(n) WHERE (a.n * b.n + c.n) % 7 = 3", true),
        "spark", new Database("Apache Spark", "(SELECT id + 1 AS i FROM range(%s))",
            "SELECT count(*) FROM range(3000000) a CROSS JOIN range(300000) b WHERE (a.id * b.id) % 7 = 3", true));

    public static void main(String[] args) throws Exception {
        Database db = DATABASES.get(args[0]);
        AdbcDataSource ds = DBeaverHarness.open(DBeaverHarness.params(args[1], null, "uri"), args[2]);
        String rows = db.rows.formatted("300000");
        check("product and tables", () -> {
            MySql.expect(db.product, ds.getInfo().getDatabaseProductName());
            int tables = 0;
            for (AdbcCatalog c : ds.getCatalogs(DBeaverHarness.MONITOR)) {
                for (AdbcSchema s : c.getSchemas(DBeaverHarness.MONITOR)) tables += s.getTables(DBeaverHarness.MONITOR).size();
            }
            System.out.println("  " + ds.getInfo().getDatabaseProductVersion() + ", " + tables + " tables");
        });
        check("names and strings", () -> {
            SQLDialect dialect = ds.getSQLDialect();
            for (String text : new String[]{"it's", "a\\b", "\\'", "\u00f1and\u00fa \ud83e\udd86", "50%_"}) {
                MySql.expect(text, one(ds, "SELECT " + dialect.getQuotedString(text) + " AS " + dialect.getQuotedIdentifier("My col", true, true)));
            }
        });
        check("overlapping results keep their own rows", () -> overlap(ds, "SELECT %si, repeat('x', 200) AS x FROM " + rows + " ORDER BY i"));
        check("row limits", () -> {
            try (DBCSession session = session(ds, DBeaverHarness.MONITOR)) {
                Postgres.expectRows(session, "SELECT i FROM " + rows + " ORDER BY i DESC", 0, 200, 200, 300000);
                Postgres.expectRows(session, "SELECT i FROM " + rows + " ORDER BY i", 200, 200, 200, 201);
                Postgres.expectRows(session, "SELECT i FROM " + rows + " ORDER BY i LIMIT 5", 0, 200, 5, 1);
                Postgres.expectRows(session, "SELECT i FROM " + rows + " WHERE i < 0", 0, 200, 0, null);
                Postgres.expectRows(session, "SELECT i FROM " + rows, 0, 0, 300000, null);
            }
        });
        check("closing a large result early does not read the rest", () -> {
            try (DBCSession session = session(ds, DBeaverHarness.MONITOR)) {
                DBCStatement st = execute(session, "SELECT i, repeat('x', 300) AS x FROM " + db.rows.formatted("1000000"));
                DBCResultSet rs = st.openResultSet();
                if (!rs.nextRow()) throw new IllegalStateException("no rows");
                long start = System.nanoTime();
                rs.close();
                st.close();
                long ms = (System.nanoTime() - start) / 1000000;
                if (ms > 5000) throw new IllegalStateException("closing took " + ms + " ms");
            }
            one(ds, "SELECT 1");
        });
        check("query after an error", () -> {
            try {
                one(ds, "SELECT nothing");
            } catch (DBCException ex) {
                System.out.println("  " + message(ex));
                one(ds, "SELECT 1");
                return;
            }
            throw new IllegalStateException("no error");
        });
        if (db.cancels) {
            check("cancel a running query", () -> cancel(ds, db.slow));
        }
        check("disconnect while a result is read", () -> closeWhileReading(() -> DBeaverHarness.open(DBeaverHarness.params(args[1], null, "uri"), args[2]),
            "SELECT i, repeat('x', 200) AS x FROM " + rows, 300000, 10));
        System.exit(failed ? 1 : 0);
    }

    static Object one(AdbcDataSource ds, String sql) throws Exception {
        try (DBCSession session = session(ds, DBeaverHarness.MONITOR); DBCStatement st = execute(session, sql); DBCResultSet rs = st.openResultSet()) {
            return rs.nextRow() ? rs.getAttributeValue(0) : null;
        }
    }

    static void cancel(AdbcDataSource ds, String sql) throws Exception {
        try (DBCSession session = session(ds, DBeaverHarness.MONITOR)) {
            DBCStatement st = session.prepareStatement(DBCStatementType.QUERY, sql, false, false, false);
            Future<String> run = POOL.submit(() -> {
                try {
                    st.executeStatement();
                    try (DBCResultSet rs = st.openResultSet()) {
                        rs.nextRow();
                    }
                    return null;
                } catch (DBCException ex) {
                    return message(ex);
                }
            });
            Thread.sleep(1500);
            if (run.isDone()) throw new IllegalStateException("the query did not run: " + run.get());
            st.cancelBlock(DBeaverHarness.MONITOR, null);
            String error = run.get(8, TimeUnit.SECONDS);
            if (error == null) throw new IllegalStateException("the query finished");
            System.out.println("  " + error);
            st.close();
        }
        one(ds, "SELECT 1");
    }
}
