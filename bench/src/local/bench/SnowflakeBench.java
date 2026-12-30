package local.bench;

import org.jkiss.dbeaver.ext.adbc.model.*;
import org.jkiss.dbeaver.model.data.DBDValueHandler;
import org.jkiss.dbeaver.model.exec.*;

import java.math.BigDecimal;
import java.sql.*;
import java.time.*;
import java.util.*;
import java.util.function.Supplier;

/**
 * JDBC and the ADBC plugin on Snowflake, interleaved in one JVM, without Snowflake's result cache.
 * Usage: SnowflakeBench driverLibrary adbcUri account keyFile setup | table rounds | table compare
 * The user is in DBUSER, and DBPROPERTY passes the key file to the ADBC driver. {@code setup} replaces "adbc_bench"."wide_1m".
 * Run {@code compare} with -Duser.timezone=UTC. Needs the snowflake-jdbc jar.
 */
public class SnowflakeBench {
    static long first; // until the first row

    interface Row { void accept(Object[] values); }

    public static void main(String[] a) throws Exception {
        AdbcDataSource ds = DBeaverHarness.open(DBeaverHarness.params(a[0], null, "uri"), a[1]);
        run(ds, "ALTER SESSION SET USE_CACHED_RESULT = FALSE");
        if (a[4].equals("setup")) {
            run(ds, "CREATE SCHEMA IF NOT EXISTS \"adbc_bench\"");
            run(ds, "CREATE OR REPLACE TABLE \"adbc_bench\".\"wide_1m\" AS SELECT i AS \"id\", MOD(i, 100000)::INT AS \"i32\", (i / 3)::FLOAT AS \"dbl\", (i * 1.2345)::NUMBER(18,4) AS \"dec\", 'name_' || i AS \"s\", MD5(i::STRING) AS \"s2\", "
                + "DATEADD(microsecond, i * 1000003, '2020-01-01'::TIMESTAMP_NTZ(6))::TIMESTAMP_NTZ(6) AS \"ts\", DATEADD(second, i, '2020-01-01 00:00:00 +00:00'::TIMESTAMP_TZ(6))::TIMESTAMP_TZ(6) AS \"tstz\", "
                + "DATEADD(day, MOD(i, 10000), '2000-01-01'::DATE) AS \"dt\", MOD(i, 2) = 0 AS \"flag\", IFF(MOD(i, 10) = 0, NULL, i) AS \"nullable_id\" FROM (SELECT ROW_NUMBER() OVER (ORDER BY 1) - 1 AS i FROM TABLE(GENERATOR(ROWCOUNT => 1000000)))");
            System.out.println("ok");
            System.exit(0);
        }
        Properties p = new Properties();
        p.put("user", System.getenv("DBUSER")); p.put("authenticator", "SNOWFLAKE_JWT"); p.put("private_key_file", a[3]);
        p.put("db", "ADBC_TEST"); p.put("warehouse", "COMPUTE_WH"); // as in the URI
        p.put("USE_CACHED_RESULT", "false");
        Connection jdbc = DriverManager.getConnection("jdbc:snowflake://" + a[2] + ".snowflakecomputing.com/", p);
        compare(ds, jdbc, a[4], () -> "SELECT * FROM " + a[4], a[5]);
        System.exit(0);
    }

    /** {@code what} is "compare", for the values, or the number of rounds, for the times. */
    static void compare(AdbcDataSource ds, Connection jdbc, String name, Supplier<String> query, String what) throws Exception {
        if (what.equals("compare")) {
            String sql = query.get();
            long[][] sums = new long[2][2];
            jdbc(jdbc, sql, 0, v -> add(sums[0], v));
            plugin(ds, sql, 0, v -> add(sums[1], v));
            System.out.println(name + " rows " + sums[0][0] + "/" + sums[1][0] + (Arrays.equals(sums[0], sums[1]) ? " SAME" : " DIFFERENT"));
            Object[][] one = new Object[2][];
            jdbc(jdbc, sql + " ORDER BY 1 LIMIT 1", 0, v -> one[0] = v.clone());
            plugin(ds, sql + " ORDER BY 1 LIMIT 1", 0, v -> one[1] = v.clone());
            for (Object[] o : one) System.out.println("  " + Arrays.toString(Arrays.stream(o).map(SnowflakeBench::text).toArray()));
            return;
        }
        String[] modes = {"all jdbc", "all plugin", "page jdbc", "page plugin"};
        Map<String, List<double[]>> times = new LinkedHashMap<>();
        int rounds = Integer.parseInt(what);
        for (int r = -1; r < rounds; r++) {
            for (int k = 0; k < 4; k++) {
                String m = modes[(k + Math.max(r, 0)) % 4];
                int limit = m.startsWith("page") ? 200 : 0;
                String sql = query.get();
                long t0 = System.nanoTime();
                long n = m.endsWith("jdbc") ? jdbc(jdbc, sql, limit, null) : plugin(ds, sql, limit, null);
                double all = (System.nanoTime() - t0) / 1e6, start = (first - t0) / 1e6;
                if (r >= 0) times.computeIfAbsent(m, x -> new ArrayList<>()).add(new double[]{all, start, all - start, n});
            }
        }
        for (String m : modes) {
            List<double[]> t = times.get(m);
            StringBuilder s = new StringBuilder(String.format("%-46s %-11s rows=%7.0f", name, m, t.get(0)[3]));
            String[] parts = {"total", "first", "read"};
            for (int i = 0; i < 3; i++) {
                int c = i;
                double[] v = t.stream().mapToDouble(x -> x[c]).sorted().toArray();
                s.append(String.format(Locale.ROOT, "  %s min=%6.0f med=%6.0f max=%6.0f", parts[i], v[0], v[v.length / 2], v[v.length - 1]));
            }
            System.out.println(s);
        }
    }

    static void run(AdbcDataSource ds, String sql) throws Exception {
        try (DBCSession s = Concurrency.session(ds, DBeaverHarness.MONITOR)) { Concurrency.execute(s, sql).close(); }
    }

    static long jdbc(Connection c, String sql, int limit, Row row) throws Exception {
        long rows = 0;
        try (Statement st = c.createStatement()) {
            if (limit > 0) st.setMaxRows(limit);
            try (ResultSet rs = st.executeQuery(sql)) {
                JdbcFetch.Getter[] g = JdbcFetch.getters(rs.getMetaData());
                Object[] v = new Object[g.length];
                for (; rs.next(); rows++) {
                    if (rows == 0) first = System.nanoTime();
                    for (int i = 0; i < g.length; i++) Bench.last = v[i] = g[i].get(rs, i + 1);
                    if (row != null) row.accept(v);
                }
            }
        }
        return rows;
    }

    static long plugin(AdbcDataSource ds, String sql, int limit, Row row) throws Exception {
        long rows = 0;
        AdbcValueHandlerProvider provider = new AdbcValueHandlerProvider();
        try (DBCSession session = Concurrency.session(ds, DBeaverHarness.MONITOR)) {
            DBCStatement st = session.prepareStatement(DBCStatementType.QUERY, sql, false, false, false);
            try {
                if (limit > 0) st.setLimit(0, limit);
                st.executeStatement();
                try (DBCResultSet rs = st.openResultSet()) {
                    List<? extends DBCAttributeMetaData> attrs = rs.getMeta().getAttributes();
                    DBDValueHandler[] h = new DBDValueHandler[attrs.size()];
                    for (int i = 0; i < h.length; i++) h[i] = provider.getValueHandler(ds, null, attrs.get(i));
                    Object[] v = new Object[h.length];
                    for (; rs.nextRow(); rows++) {
                        if (rows == 0) first = System.nanoTime();
                        for (int i = 0; i < h.length; i++) Bench.last = v[i] = h[i].fetchValueObject(session, rs, attrs.get(i), i);
                        if (row != null) row.accept(v);
                    }
                }
            } finally {
                st.close();
            }
        }
        return rows;
    }

    static void add(long[] sum, Object[] values) {
        long h = 1125899906842597L;
        for (Object o : values) for (char c : (text(o) + "|").toCharArray()) h = 31 * h + c;
        sum[0]++;
        sum[1] += h * h + h;
    }

    static String text(Object o) {
        if (o instanceof Double d) return d.toString();
        if (o instanceof Number n) return new BigDecimal(n.toString()).stripTrailingZeros().toPlainString();
        if (o instanceof java.sql.Date d) return d.toLocalDate().toString();
        if (o instanceof Timestamp t) return t.toInstant().toString(); // the JVM runs in UTC for this
        if (o instanceof LocalDateTime t) return t.toInstant(ZoneOffset.UTC).toString();
        if (o instanceof OffsetDateTime t) return t.toInstant().toString();
        return String.valueOf(o);
    }
}
