package local.bench;

import org.jkiss.dbeaver.ext.adbc.arrow.AdbcNativeConnection;
import org.jkiss.dbeaver.ext.adbc.model.AdbcDataSource;
import org.jkiss.dbeaver.ext.adbc.model.AdbcValueHandlerProvider;
import org.jkiss.dbeaver.model.data.DBDValueHandler;
import org.jkiss.dbeaver.model.exec.*;

import java.sql.*;
import java.util.*;

/**
 * JDBC and the ADBC plugin on PostgreSQL, interleaved in one JVM as in {@link Interleaved}.
 * Usage: PostgresBench driverLibrary adbcUri jdbcUrl setup | shape rounds
 * {@code setup} replaces the tables narrow_1m, wide_1m and wide_100k, so use a scratch database.
 * Modes: all rows through JDBC, the plugin, and the driver's own COPY streaming, which the plugin does not use because
 * overlapping results break it; then the first 200 rows, as the results grid asks for them, through JDBC and the plugin.
 */
public class PostgresBench {

    static final int PAGE = 200;

    public static void main(String[] a) throws Exception {
        String lib = a[0], uri = a[1], shape = a[3];
        try (Connection jdbc = DriverManager.getConnection(a[2])) {
            if (shape.equals("setup")) {
                setup(jdbc);
                return;
            }
            String sql = "SELECT * FROM " + shape;
            int rounds = Integer.parseInt(a[4]);
            long rows = shape.endsWith("_100k") ? 100_000 : 1_000_000;
            AdbcNativeConnection adbc = AdbcNativeConnection.open(lib, null, Map.of("uri", uri));
            AdbcDataSource ds = DBeaverHarness.open(DBeaverHarness.params(lib, null, "uri"), uri);
            Map<String, Bench.Run> modes = new LinkedHashMap<>();
            modes.put("all jdbc", s -> Bench.jdbc(jdbc, s));
            modes.put("all plugin", s -> Bench.dbeaver(ds, s));
            modes.put("all copy", s -> Interleaved.colwise(adbc, s));
            modes.put("page jdbc", s -> pageJdbc(jdbc, s));
            modes.put("page plugin", s -> pagePlugin(ds, s));
            List<String> names = new ArrayList<>(modes.keySet());
            Map<String, List<Double>> times = new LinkedHashMap<>();
            for (int r = -3; r < rounds; r++) {
                for (int k = 0; k < names.size(); k++) {
                    String m = names.get((k + Math.max(r, 0)) % names.size());
                    long t0 = System.nanoTime();
                    long n = modes.get(m).run(sql);
                    double ms = (System.nanoTime() - t0) / 1e6;
                    if (n != (m.startsWith("page") ? PAGE : rows)) throw new IllegalStateException(m + ": " + n + " rows");
                    if (r >= 0) times.computeIfAbsent(m, x -> new ArrayList<>()).add(ms);
                }
            }
            for (String m : names) {
                List<Double> t = times.get(m);
                Collections.sort(t);
                System.out.printf(Locale.ROOT, "%-9s %-11s min=%7.1f p25=%7.1f med=%7.1f%n", shape, m, t.get(0), t.get(t.size() / 4), t.get(t.size() / 2));
            }
            ds.close();
            adbc.close();
        }
    }

    static long pageJdbc(Connection c, String sql) throws Exception {
        long rows = 0;
        try (Statement st = c.createStatement()) {
            st.setMaxRows(PAGE);
            try (ResultSet rs = st.executeQuery(sql)) {
                JdbcFetch.Getter[] g = JdbcFetch.getters(rs.getMetaData());
                for (; rs.next(); rows++) {
                    for (int i = 0; i < g.length; i++) Bench.last = g[i].get(rs, i + 1);
                }
            }
        }
        return rows;
    }

    static long pagePlugin(AdbcDataSource ds, String sql) throws Exception {
        long rows = 0;
        AdbcValueHandlerProvider provider = new AdbcValueHandlerProvider();
        try (DBCSession session = Concurrency.session(ds, DBeaverHarness.MONITOR)) {
            DBCStatement st = session.prepareStatement(DBCStatementType.QUERY, sql, false, false, false);
            try {
                st.setLimit(0, PAGE);
                st.executeStatement();
                try (DBCResultSet rs = st.openResultSet()) {
                    List<? extends DBCAttributeMetaData> attrs = rs.getMeta().getAttributes();
                    DBDValueHandler[] handlers = new DBDValueHandler[attrs.size()];
                    for (int i = 0; i < handlers.length; i++) handlers[i] = provider.getValueHandler(ds, null, attrs.get(i));
                    for (; rs.nextRow(); rows++) {
                        for (int i = 0; i < handlers.length; i++) Bench.last = handlers[i].fetchValueObject(session, rs, attrs.get(i), i);
                    }
                }
            } finally {
                st.close();
            }
        }
        return rows;
    }

    /** The same columns as {@link Setup} creates in DuckDB. */
    static void setup(Connection c) throws SQLException {
        try (Statement s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS narrow_1m, wide_1m, wide_100k");
            s.execute("CREATE TABLE narrow_1m AS SELECT i::bigint AS id, (i % 1000)::integer AS a, i * 0.5::float8 AS b, (i * 7)::bigint AS c FROM generate_series(0, 999999) i");
            for (String[] t : new String[][]{{"wide_1m", "999999"}, {"wide_100k", "99999"}}) {
                s.execute("CREATE TABLE " + t[0] + " AS SELECT i::bigint AS id, (i % 100000)::integer AS i32, (i / 3.0)::float8 AS dbl, (i * 1.2345)::numeric(18,4) AS dec, " +
                    "'name_' || i AS s, md5(i::text) AS s2, timestamp '2020-01-01' + i * interval '1.000003 s' AS ts, to_timestamp(1577836800 + i) AS tstz, " +
                    "date '2000-01-01' + i % 10000 AS dt, i % 2 = 0 AS flag, CASE WHEN i % 10 = 0 THEN NULL ELSE i END::bigint AS nullable_id FROM generate_series(0, " + t[1] + ") i");
            }
            // Outside a transaction; keeps autovacuum from running during the measurement
            for (String t : new String[]{"narrow_1m", "wide_1m", "wide_100k"}) s.execute("VACUUM ANALYZE " + t);
        }
        System.out.println("ok");
    }
}
