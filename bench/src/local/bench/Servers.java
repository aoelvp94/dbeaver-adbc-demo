package local.bench;

import org.jkiss.dbeaver.ext.adbc.arrow.AdbcNativeConnection;
import org.jkiss.dbeaver.ext.adbc.model.*;
import org.jkiss.dbeaver.model.exec.*;
import org.jkiss.dbeaver.model.sql.SQLDialect;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static local.bench.Concurrency.*;

/**
 * Checks for ClickHouse, DataFusion, Trino, Spark, BigQuery, Snowflake, SQL Server and Flight SQL (GizmoSQL). Usage:
 * Servers clickhouse|datafusion|trino|spark|bigquery|snowflake|mssql|gizmosql driverLibrary uri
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
        "mssql", new Database("Microsoft SQL Server", "(SELECT value AS i FROM GENERATE_SERIES(1, %s)) AS n",
            "SELECT COUNT_BIG(*) FROM GENERATE_SERIES(1, 3000000) a, GENERATE_SERIES(1, 300000) b WHERE CAST(a.value AS BIGINT) * b.value % 7 = 3", true),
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
        boolean sqlServer = args[0].equals("mssql");
        String repeat = sqlServer ? "REPLICATE" : "repeat";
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
        check("overlapping results keep their own rows", () -> overlap(ds, "SELECT %si, " + repeat + "('x', 200) AS x FROM " + rows + " ORDER BY i"));
        check("row limits", () -> {
            try (DBCSession session = session(ds, DBeaverHarness.MONITOR)) {
                Postgres.expectRows(session, "SELECT i FROM " + rows + " ORDER BY i DESC", 0, 200, 200, 300000);
                Postgres.expectRows(session, "SELECT i FROM " + rows + " ORDER BY i", 200, 200, 200, 201);
                Postgres.expectRows(session, sqlServer ? "SELECT TOP 5 i FROM " + rows + " ORDER BY i" : "SELECT i FROM " + rows + " ORDER BY i LIMIT 5", 0, 200, 5, 1);
                Postgres.expectRows(session, "SELECT i FROM " + rows + " WHERE i < 0", 0, 200, 0, null);
                Postgres.expectRows(session, "SELECT i FROM " + rows, 0, 0, 300000, null);
            }
        });
        if (sqlServer) {
            check("row limits do not reach changes", () -> {
                try (DBCSession session = session(ds, DBeaverHarness.MONITOR)) {
                    Postgres.expectRows(session, "SELECT 1 AS i UNION ALL SELECT 2 UNION ALL SELECT 3", 0, 2, 2, 1);
                    limited(session, "SELECT i INTO #limited FROM " + db.rows.formatted("10"));
                    MySql.expect("10", String.valueOf(one(ds, "SELECT COUNT(*) FROM #limited")));
                    limited(session, "WITH t AS (SELECT i FROM #limited) UPDATE t SET i = 0");
                    MySql.expect("10", String.valueOf(one(ds, "SELECT COUNT(*) FROM #limited WHERE i = 0")));
                    execute(session, "DROP TABLE #limited").close();
                }
            });
            // true: the decimals come as bytes, see SqlServerQuery
            Map<String, Boolean> queries = new LinkedHashMap<>();
            queries.put("SELECT * FROM (VALUES (CAST(0 AS DECIMAL(1,0)), CAST(-0.01 AS DECIMAL(5,2)), CAST(4294967295 AS DECIMAL(10,0)), CAST(-9223372036854775807 AS DECIMAL(19,0)), "
                + "CAST(-99999999999999999999999999999.999999999 AS DECIMAL(38,9)), CAST(-922337203685477.5808 AS MONEY), CAST(214748.3647 AS SMALLMONEY)), "
                + "(9, 999.99, 4294967296, 9223372036854775808, 99999999999999999999999999999.999999999, 922337203685477.5807, -214748.3648), (-9, 0, -1, 0, 0.000000001, 0, 0), "
                + "(NULL, NULL, NULL, NULL, NULL, NULL, NULL)) AS t (a, b, c, d, e, f, g)", true);
            queries.put("SELECT id, bo, ti, si, bi, de, d18, d38, mo, sm, r, dp, c, v, vm, nc, nv, nm, da, t0, t3, t6, t7, dt, sd, d0, d2, ms_d7, o0, o6, ms_o7, u, b, vb, vbm FROM types_all ORDER BY id DESC", true);
            queries.put("SELECT * FROM types_all", false); // has types that WITH RESULT SETS does not get
            queries.put("SELECT CAST(1.5 AS NUMERIC(5,3)) AS [a]]b], 'it''s' AS [c d], NCHAR(55357) + NCHAR(56832) AS e, CAST(NCHAR(26085) AS VARCHAR(10)) COLLATE Latin1_General_100_CI_AS_SC_UTF8 AS f, "
                + "CAST(NCHAR(1078) COLLATE Cyrillic_General_CI_AS AS VARCHAR(10)) AS g -- a comment", true);
            queries.put("WITH q AS (SELECT CAST(i AS DECIMAL(9,2)) AS i FROM " + db.rows.formatted("5") + ") SELECT i, i FROM q UNION ALL SELECT 7, (SELECT MAX(i) FROM q) ORDER BY 1 DESC;", true);
            queries.put("SELECT CAST(1 AS MONEY)", false); // no name
            queries.put("SELECT CAST(1 AS MONEY) AS a SELECT CAST(2 AS MONEY) AS b", false);
            queries.put("SELECT 1.5 AS a, 'x\\\ny' AS b", false); // SQL Server removes the backslash and the line break from the text, also inside another one
            queries.put("SELECT a FROM #decimals", true);
            check("decimals of all rows are the same as those of a few", () -> {
                try (DBCSession session = session(ds, DBeaverHarness.MONITOR)) {
                    execute(session, "SELECT CAST(2.50 AS DECIMAL(9,2)) AS a INTO #decimals").close();
                    for (Map.Entry<String, Boolean> query : queries.entrySet()) {
                        java.lang.reflect.Field field = AdbcDataSource.class.getDeclaredField("connection");
                        field.setAccessible(true);
                        boolean converted = ((AdbcNativeConnection) field.get(ds)).describeSqlServer(query.getKey()) != null;
                        if (converted != query.getValue()) throw new IllegalStateException("converted: " + converted + ", " + query.getKey());
                        List<String> few = describe(session, query.getKey(), 9000), all = describe(session, query.getKey(), 0);
                        for (int i = 0; i < few.size(); i++) MySql.expect(few.get(i), i < all.size() ? all.get(i) : "the end");
                        MySql.expect(few.size(), all.size());
                    }
                    execute(session, "DROP TABLE #decimals").close();
                }
            });
            check("the connection is encrypted", () -> MySql.expect("TRUE",
                String.valueOf(one(ds, "SELECT encrypt_option FROM sys.dm_exec_connections WHERE session_id = @@SPID"))));
        }
        check("closing a large result early does not read the rest", () -> {
            try (DBCSession session = session(ds, DBeaverHarness.MONITOR)) {
                DBCStatement st = execute(session, "SELECT i, " + (sqlServer ? "CAST(i AS DECIMAL(18,2)) AS d, " : "") + repeat + "('x', 300) AS x FROM " + db.rows.formatted("1000000"));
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
            "SELECT i, " + repeat + "('x', 200) AS x FROM " + rows, 300000, 10));
        System.exit(failed ? 1 : 0);
    }

    /** Runs a statement with a limit of 2 rows. */
    static void limited(DBCSession session, String sql) throws Exception {
        try (DBCStatement st = session.prepareStatement(DBCStatementType.SCRIPT, sql, false, false, false)) {
            st.setLimit(0, 2);
            st.executeStatement();
        }
    }

    /** A line for each column, then one for each value. */
    static List<String> describe(DBCSession session, String sql, long limit) throws Exception {
        List<String> lines = new ArrayList<>();
        DBCStatement st = session.prepareStatement(DBCStatementType.QUERY, sql, false, false, false);
        try {
            st.setLimit(0, limit);
            st.executeStatement();
            try (DBCResultSet rs = st.openResultSet()) {
                int count = rs.getMeta().getAttributes().size();
                for (DBCAttributeMetaData a : rs.getMeta().getAttributes()) {
                    lines.add(a.getName() + " " + a.getFullTypeName() + " " + a.getTypeID() + " " + a.getDataKind() + " " + a.getPrecision() + " " + a.getScale()
                        + " " + a.getMaxLength() + " " + a.isRequired());
                }
                while (rs.nextRow()) {
                    for (int i = 0; i < count; i++) {
                        Object value = rs.getAttributeValue(i);
                        lines.add(i + ": " + (value instanceof byte[] bytes ? HexFormat.of().formatHex(bytes) : value));
                    }
                }
            }
        } finally {
            st.close();
        }
        return lines;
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
