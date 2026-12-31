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
    static final long LARGE = 3000000;
    static final String LARGE_QUERY = "SELECT i, repeat('x', 200) FROM generate_series(1, " + LARGE + ") t(i) /* bench large */";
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
        check("rows across chunks", () -> {
            try (Source s = open(lib, uri)) {
                chunks(s.ds(), 0, 0, 20001);
                chunks(s.ds(), 8190, 8200, 8200);
                chunks(s.ds(), 0, 8192, 8192);
            }
        });
        check("result closed early", () -> {
            try (Source s = open(lib, uri)) {
                closeEarly(lib, uri, s.ds());
            }
        });
        check("result closed early in a transaction", () -> {
            try (Source s = open(lib, uri); DBCSession session = session(s.ds(), DBeaverHarness.MONITOR)) {
                execute(session, "BEGIN").close();
                execute(session, "CREATE TEMP TABLE bench_copy AS SELECT 7 AS i").close();
                readSome(session, 10);
                expectRows(session, "SELECT i FROM bench_copy", 0, 0, 1, 7);
                execute(session, "COMMIT").close();
                expectRows(session, "SELECT i FROM bench_copy -- comment", 0, 0, 1, 7);
                expectRows(session, "/* a */ TABLE bench_copy ; \n", 0, 0, 1, 7);
            }
        });
        check("query while a large result is open", () -> {
            try (Source s = open(lib, uri); DBCSession session = session(s.ds(), DBeaverHarness.MONITOR)) {
                DBCStatement st = execute(session, LARGE_QUERY);
                try (DBCResultSet rs = st.openResultSet()) {
                    long rows = 0, sum = 0;
                    while (rs.nextRow()) {
                        sum += ((Number) rs.getAttributeValue(0)).longValue();
                        if (++rows == 1) expectRows(session, "SELECT 5", 0, 0, 1, 5);
                    }
                    if (rows != LARGE || sum != LARGE * (LARGE + 1) / 2) throw new IllegalStateException(rows + " rows, sum " + sum);
                } finally {
                    st.close();
                }
            }
        });
        check("error after the first rows", () -> {
            try (Source s = open(lib, uri)) {
                try {
                    query(s.ds(), "SELECT 1 / (i - 900000), repeat('x', 200) FROM generate_series(1, 1000000) t(i)", 0);
                    throw new IllegalStateException("no error");
                } catch (DBCException ex) {
                    System.out.println("  " + message(ex));
                }
                query(s.ds(), SMALL_QUERY, 5000);
            }
        });
        check("types look as in PostgreSQL", () -> {
            try (Source s = open(lib, uri)) {
                types(s.ds());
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
        check("disconnect while a result is read", () -> closeWhileReading(() -> open(lib, uri).ds(),
            "SELECT i, repeat('x', 200) FROM generate_series(1, 300000) i", 300000, 20));
        System.exit(failed ? 1 : 0);
    }

    /** The server must stop, and the next query must get its own rows. Closing at different points also covers a result that has just ended. */
    static void closeEarly(String lib, String uri, AdbcDataSource ds) throws Exception {
        try (DBCSession session = session(ds, DBeaverHarness.MONITOR)) {
            for (int i = 0; i < 20; i++) {
                readSome(session, i * 997);
                expectRows(session, "SELECT " + i, 0, 0, 1, i);
            }
            for (int i = 0; i < 100; i++) {
                DBCStatement st = execute(session, "SELECT i FROM generate_series(1, " + i * 200 + ") t(i)");
                st.close();
                expectRows(session, "SELECT " + i, 0, 0, 1, i);
            }
            readSome(session, 1);
            try (Source other = open(lib, uri); DBCSession watch = session(other.ds(), DBeaverHarness.MONITOR)) {
                expectRows(watch, "SELECT count(*) FROM pg_stat_activity WHERE state = 'active' AND query LIKE '%bench large%'"
                    + " AND pid <> pg_backend_pid()", 0, 0, 1, 0);
            }
        }
    }

    static void readSome(DBCSession session, int rows) throws Exception {
        DBCStatement st = execute(session, LARGE_QUERY);
        try (DBCResultSet rs = st.openResultSet()) {
            for (int i = 1; i <= rows; i++) {
                if (!rs.nextRow() || ((Number) rs.getAttributeValue(0)).intValue() != i) throw new IllegalStateException("row " + i);
            }
        } finally {
            st.close();
        }
    }

    /** The plugin converts a batch 8192 rows at a time; no value may move or change at the edges, with NULLs only near them. */
    static void chunks(AdbcDataSource ds, long offset, long limit, int expected) throws Exception {
        String sql = "SELECT i::bigint, i::int, (i % 30000)::smallint, i::real, i / 4.0::float8, 'v' || i,"
            + " CASE WHEN i % 8192 NOT IN (0, 1, 8191) THEN i END::bigint, CASE WHEN i % 8192 NOT IN (0, 1, 8191) THEN 'n' || i END"
            + " FROM generate_series(0, 20000) i ORDER BY 1";
        try (DBCSession session = session(ds, DBeaverHarness.MONITOR)) {
            DBCStatement st = session.prepareStatement(DBCStatementType.QUERY, sql, false, false, false);
            try {
                if (limit > 0) st.setLimit(offset, limit);
                st.executeStatement();
                try (DBCResultSet rs = st.openResultSet()) {
                    int rows = 0;
                    for (; rs.nextRow(); rows++) {
                        int i = (int) offset + rows;
                        boolean empty = i % 8192 <= 1 || i % 8192 == 8191;
                        Object[] row = {(long) i, i, (short) (i % 30000), (float) i, i / 4.0, "v" + i, empty ? null : (long) i, empty ? null : "n" + i};
                        for (int c = 0; c < row.length; c++) {
                            Object value = rs.getAttributeValue(c);
                            if (!java.util.Objects.equals(row[c], value)) {
                                throw new IllegalStateException("row " + i + ", column " + c + ": " + value + " instead of " + row[c]);
                            }
                        }
                    }
                    if (rows != expected) throw new IllegalStateException(rows + " rows instead of " + expected);
                }
            } finally {
                st.close();
            }
        }
    }

    /** The values of types without an Arrow equivalent must be the server's own text for them, alone and in an array. format() is used because a cast to text adds /32 to inet. */
    static void types(AdbcDataSource ds) throws Exception {
        String random = " FROM generate_series(1, 3000) i";
        String[][] types = {
            {"uuid", "SELECT gen_random_uuid()" + random},
            {"inet", "VALUES ('10.1.2.3/8'), ('10.1.2.3'), ('0.0.0.0/0'), ('::'), ('::1'), ('::2/64'), ('2001:db8::1'), ('::ffff:1.2.3.4'),"
                + " ('::1.2.3.4'), ('::ffff:0:1.2.3.4'), ('1:0:0:2:0:0:0:3'), ('1:0:0:2:3:0:0:4'), ('1:0:2:3:4:5:6:7'), ('1::'), ('1:2:3:4:5:6:7:8')"},
            {"inet", "SELECT (SELECT string_agg(CASE WHEN random() < 0.6 THEN '0' ELSE to_hex((random() * 65535)::int) END, ':')"
                + " FROM generate_series(1, 8) g WHERE i > 0) || '/' || i % 129" + random},
            {"cidr", "VALUES ('10.0.0.0/8'), ('10.1.2.3'), ('2001:db8::/32'), ('::/0')"},
            {"macaddr", "VALUES ('08:00:2b:01:02:ff')"},
            {"macaddr8", "VALUES ('08:00:2b:01:02:03:04:ff')"},
            {"xml", "VALUES ('<a>h\u00e9llo</a>'), ('')"},
            {"bit(10)", "SELECT (i % 1024)::bit(10)::text" + random},
            {"varbit", "VALUES (''), ('1'), ('10101010'), ('101010101')"},
            {"timetz", "VALUES ('12:34:56.789+02'), ('00:00:00-03:30'), ('24:00:00+00'), ('23:59:59.999999-15:59:59'), ('01:02:03.000001+05:45'), ('01:00-00:30')"},
            {"int4range", "VALUES ('[1,5)'), ('(,)'), ('[-3,)'), ('(,7]'), ('empty')"},
            {"int8range", "VALUES ('[-9007199254740993,9007199254740993)')"},
            {"numrange", "VALUES ('[1.5,2]'), ('(-0.00010,1e30)'), ('[0,0.0]'), ('[10000,100000000)'), ('[-Infinity,NaN]'), ('(-12345678.90,0.000000001]')"},
            {"numrange", "SELECT '[' || -(random() * 10 ^ (i % 12))::numeric(30, 9) || ',' || (random() * 10 ^ (i % 20))::numeric || ']'" + random},
            {"daterange", "VALUES ('[2020-01-01,2020-02-01)'), ('[0044-03-15 BC,infinity)'), ('[1999-12-31,12020-01-01)')"},
            {"tsrange", "VALUES ('[2020-01-01 10:00,)'), ('(1999-12-31 23:59:59.5,infinity]'), ('[0044-03-15 01:02:03.000001 BC,1583-01-01)'), ('[-infinity,12020-01-01)')"},
            {"tstzrange", "VALUES ('[2020-01-01 10:00+03,2020-01-01 10:00:00.25-03]')"},
            {"int4multirange", "VALUES ('{}'), ('{[1,3),[5,8)}')"},
            {"int8multirange", "VALUES ('{[1,3)}')"},
            {"nummultirange", "VALUES ('{[1.5,3),(4,)}')"},
            {"datemultirange", "VALUES ('{[2020-01-01,2020-02-01)}')"},
            {"tsmultirange", "VALUES ('{[2020-01-01,2020-02-01),[2021-01-01,)}')"},
            {"tstzmultirange", "VALUES ('{[2020-01-01+00,2020-02-01+00)}')"},
        };
        try (DBCSession session = session(ds, DBeaverHarness.MONITOR)) {
            execute(session, "SET TimeZone = 'UTC'").close();
            execute(session, "SET DateStyle = 'ISO'").close();
            int values = 0;
            for (String[] type : types) {
                values += sameText(session, type[0], "SELECT v, CASE WHEN v IS NOT NULL THEN format('%s', v) END, ARRAY[v, NULL]"
                    + " FROM (SELECT t::" + type[0] + " AS v FROM (" + type[1] + ") x(t) UNION ALL SELECT NULL) y");
            }
            // PostgreSQL rejects a locale the machine does not have
            String money = "SELECT v, v::numeric::text, ARRAY[v, NULL] FROM (SELECT t::numeric::money AS v"
                + " FROM (VALUES ('12.34'), ('-1234567.89'), ('0'), ('0.05')) x(t) UNION ALL SELECT NULL) y";
            for (String locale : new String[]{"C", "en_US.UTF-8", "ja_JP.UTF-8"}) {
                try {
                    execute(session, "SET lc_monetary = '" + locale + "'").close();
                } catch (DBCException ex) {
                    System.out.println("  no locale " + locale + ", skipped");
                    continue;
                }
                values += sameText(session, "money", money);
            }
            System.out.println("  " + values + " values of " + (types.length + 1) + " types");
        }
    }

    /** Columns: the value, its text, an array of the value and NULL. */
    static int sameText(DBCSession session, String type, String sql) throws Exception {
        // The driver returns an array of ranges as a single binary value
        boolean array = !type.endsWith("range") || type.endsWith("multirange");
        DBCStatement st = session.prepareStatement(DBCStatementType.QUERY, sql, false, false, false);
        try {
            st.executeStatement();
            int n = 0;
            try (DBCResultSet rs = st.openResultSet()) {
                String shown = rs.getMeta().getAttributes().get(0).getTypeName();
                if (!type.startsWith(shown)) throw new IllegalStateException("type " + shown + " instead of " + type);
                while (rs.nextRow()) {
                    n++;
                    Object value = rs.getAttributeValue(0), text = rs.getAttributeValue(1);
                    if (!java.util.Objects.equals(value == null ? null : value.toString(), text)
                        || array && !java.util.Arrays.asList(value, null).equals(rs.getAttributeValue(2))) {
                        throw new IllegalStateException(type + ": " + value + ", in an array " + rs.getAttributeValue(2) + ", instead of " + text);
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
