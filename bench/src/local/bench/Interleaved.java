package local.bench;

import org.apache.arrow.adbc.core.AdbcStatement;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.jkiss.dbeaver.ext.adbc.arrow.AdbcNativeConnection;
import org.jkiss.dbeaver.ext.adbc.arrow.ArrowValues;
import org.jkiss.dbeaver.ext.adbc.model.AdbcDataSource;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.*;

/**
 * Interleaved comparison in one JVM, for measuring reader changes on a loaded machine.
 * Usage (from bench/): Interleaved engine shape rounds
 * Modes per round, in rotating order: jdbc (as in Bench), percell (Bench adbc-rows: one reader call per cell),
 * colwise (ArrowValues.readColumn per batch column), dbeaver (the plugin DBCResultSet path, as in Bench adbc-dbeaver).
 * Three unmeasured warmup rounds; prints min, p25 and median per mode.
 */
public class Interleaved {
    public static void main(String[] a) throws Exception {
        Engines e = Engines.of(a[0], Path.of("data"), Path.of("native"));
        String sql = "SELECT * FROM " + a[1];
        int rounds = Integer.parseInt(a[2]);
        Connection jdbc = DriverManager.getConnection(e.jdbcUrl());
        AdbcNativeConnection adbc = AdbcNativeConnection.open(e.adbcLib(), e.entrypoint(), e.adbcOptions());
        AdbcDataSource ds = DBeaverHarness.open(e.harnessParams(), e.dbPath());
        Map<String, Bench.Run> modes = new LinkedHashMap<>();
        modes.put("jdbc", s -> Bench.jdbc(jdbc, s));
        modes.put("percell", s -> Bench.adbc(adbc, s, true));
        modes.put("colwise", s -> colwise(adbc, s));
        modes.put("dbeaver", s -> Bench.dbeaver(ds, s));
        Map<String, List<Double>> times = new LinkedHashMap<>();
        List<String> names = new ArrayList<>(modes.keySet());
        for (int r = -3; r < rounds; r++) {
            for (int k = 0; k < names.size(); k++) {
                String m = names.get((k + Math.max(r, 0)) % names.size());
                long t0 = System.nanoTime();
                modes.get(m).run(sql);
                double ms = (System.nanoTime() - t0) / 1e6;
                if (r >= 0) times.computeIfAbsent(m, x -> new ArrayList<>()).add(ms);
            }
        }
        for (var en : times.entrySet()) {
            List<Double> t = en.getValue(); Collections.sort(t);
            System.out.printf(Locale.ROOT, "%-7s %-9s %-8s min=%6.1f p25=%6.1f med=%6.1f%n", a[0], a[1], en.getKey(), t.get(0), t.get(t.size() / 4), t.get(t.size() / 2));
        }
        jdbc.close(); adbc.close(); ds.close();
    }

    static long colwise(AdbcNativeConnection c, String sql) throws Exception {
        long rows = 0;
        try (AdbcStatement st = c.getConnection().createStatement()) {
            st.setSqlQuery(sql);
            try (AdbcStatement.QueryResult qr = st.executeQuery()) {
                ArrowReader reader = qr.getReader();
                VectorSchemaRoot root = reader.getVectorSchemaRoot();
                while (reader.loadNextBatch()) {
                    int n = root.getRowCount();
                    List<FieldVector> v = root.getFieldVectors();
                    Object[][] cols = new Object[v.size()][];
                    for (int i = 0; i < cols.length; i++) cols[i] = ArrowValues.readColumn(v.get(i), n);
                    Object[] row = new Object[cols.length];
                    for (int r = 0; r < n; r++) {
                        for (int i = 0; i < cols.length; i++) {
                            row[i] = cols[i][r];
                            if (row[i] != null) Bench.sink++;
                        }
                        Bench.last = row[0];
                    }
                    rows += n;
                }
            }
        }
        return rows;
    }
}
