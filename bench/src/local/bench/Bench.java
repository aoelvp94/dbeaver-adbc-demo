package local.bench;

import org.apache.arrow.adbc.core.AdbcStatement;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.jkiss.dbeaver.ext.adbc.arrow.AdbcNativeConnection;
import org.jkiss.dbeaver.ext.adbc.arrow.ArrowColumnReader;
import org.jkiss.dbeaver.ext.adbc.arrow.ArrowValues;
import org.jkiss.dbeaver.ext.adbc.arrow.ShortDecimals;
import org.jkiss.dbeaver.ext.adbc.model.AdbcDataSource;
import org.jkiss.dbeaver.ext.adbc.model.AdbcValueHandlerProvider;
import org.jkiss.dbeaver.model.data.DBDValueHandler;
import org.jkiss.dbeaver.model.exec.*;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryType;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Usage: Bench engine shape mode warmup rounds dataDir nativeDir
 * mode: jdbc | adbc-arrow | adbc-rows | adbc-dbeaver
 */
public class Bench {

    static long sink;
    static volatile Object last;

    interface Run {
        long run(String sql) throws Exception;
    }

    public static void main(String[] args) throws Exception {
        String engine = args[0], shape = args[1], mode = args[2];
        int warmup = Integer.parseInt(args[3]), rounds = Integer.parseInt(args[4]);
        Engines e = Engines.of(engine, Path.of(args[5]), Path.of(args[6]));
        String sql = "SELECT * FROM " + shape;
        List<AutoCloseable> resources = new ArrayList<>();
        Run run = switch (mode) {
            case "jdbc" -> {
                Connection c = DriverManager.getConnection(e.jdbcUrl());
                resources.add(c);
                yield s -> jdbc(c, s);
            }
            case "adbc-arrow", "adbc-rows" -> {
                AdbcNativeConnection c = AdbcNativeConnection.open(e.adbcLib(), e.entrypoint(), e.adbcOptions());
                resources.add(c);
                boolean rows = mode.equals("adbc-rows");
                yield s -> adbc(c, s, rows);
            }
            case "adbc-dbeaver" -> {
                AdbcDataSource ds = DBeaverHarness.open(e.harnessParams(), e.dbPath());
                resources.add(ds::close);
                yield s -> dbeaver(ds, s);
            }
            default -> throw new IllegalArgumentException(mode);
        };
        long rows = 0;
        for (int i = 0; i < warmup; i++) {
            rows = run.run(sql);
        }
        double[] times = new double[rounds];
        for (int i = 0; i < rounds; i++) {
            long t0 = System.nanoTime();
            rows = run.run(sql);
            times[i] = (System.nanoTime() - t0) / 1e6;
        }
        for (AutoCloseable r : resources) {
            r.close();
        }
        double[] sorted = times.clone();
        Arrays.sort(sorted);
        double median = sorted[rounds / 2];
        long heapPeak = 0;
        for (MemoryPoolMXBean pool : ManagementFactory.getMemoryPoolMXBeans()) {
            if (pool.getType() == MemoryType.HEAP && pool.getPeakUsage() != null) {
                heapPeak += pool.getPeakUsage().getUsed();
            }
        }
        // Linux: VmHWM from /proc. Elsewhere -1; run_bench.sh fills it in from "/usr/bin/time -l" on macOS.
        Path status = Path.of("/proc/self/status");
        long rssPeakKb = !Files.exists(status) ? -1 : Files.readAllLines(status).stream()
            .filter(l -> l.startsWith("VmHWM:")).map(l -> l.replaceAll("\\D", "")).mapToLong(Long::parseLong).findFirst().orElse(-1);
        StringBuilder ts = new StringBuilder();
        for (double t : times) {
            ts.append(ts.isEmpty() ? "" : ",").append(String.format(Locale.ROOT, "%.1f", t));
        }
        System.out.printf(Locale.ROOT,
            "{\"engine\":\"%s\",\"shape\":\"%s\",\"mode\":\"%s\",\"rows\":%d,\"warmup\":%d,\"times_ms\":[%s],\"median_ms\":%.1f,\"heap_peak_mb\":%.1f,\"rss_peak_mb\":%.1f,\"sink\":%d}%n",
            engine, shape, mode, rows, warmup, ts, median, heapPeak / 1048576.0, rssPeakKb / 1024.0, sink);
    }

    static long jdbc(Connection c, String sql) throws Exception {
        long rows = 0;
        try (Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            JdbcFetch.Getter[] g = JdbcFetch.getters(rs.getMetaData());
            Object[] row = new Object[g.length];
            while (rs.next()) {
                for (int i = 0; i < g.length; i++) {
                    row[i] = g[i].get(rs, i + 1);
                    if (row[i] != null) sink++;
                }
                last = row[0];
                rows++;
            }
        }
        return rows;
    }

    static long adbc(AdbcNativeConnection c, String sql, boolean materialize) throws Exception {
        long rows = 0;
        try (AdbcStatement st = c.getConnection().createStatement()) {
            st.setSqlQuery(sql);
            try (AdbcStatement.QueryResult qr = st.executeQuery()) {
                ArrowReader reader = qr.getReader();
                VectorSchemaRoot root = reader.getVectorSchemaRoot();
                ShortDecimals.prepare(root);
                while (reader.loadNextBatch()) {
                    int n = root.getRowCount();
                    if (materialize) {
                        List<FieldVector> vectors = root.getFieldVectors();
                        ArrowColumnReader[] cols = new ArrowColumnReader[vectors.size()];
                        for (int i = 0; i < cols.length; i++) cols[i] = ArrowValues.reader(vectors.get(i));
                        Object[] row = new Object[cols.length];
                        for (int r = 0; r < n; r++) {
                            for (int i = 0; i < cols.length; i++) {
                                row[i] = cols[i].read(r);
                                if (row[i] != null) sink++;
                            }
                            last = row[0];
                        }
                    } else {
                        for (FieldVector v : root.getFieldVectors()) sink += v.getNullCount();
                    }
                    rows += n;
                }
            }
        }
        return rows;
    }

    static long dbeaver(AdbcDataSource ds, String sql) throws Exception {
        long rows = 0;
        AdbcValueHandlerProvider provider = new AdbcValueHandlerProvider();
        try (DBCSession session = ds.openSession(DBeaverHarness.MONITOR, DBCExecutionPurpose.USER, "")) {
            DBCStatement st = session.prepareStatement(DBCStatementType.QUERY, sql, false, false, false);
            try {
                st.executeStatement();
                try (DBCResultSet rs = st.openResultSet()) {
                    List<? extends DBCAttributeMetaData> attrs = rs.getMeta().getAttributes();
                    DBDValueHandler[] handlers = new DBDValueHandler[attrs.size()];
                    for (int i = 0; i < handlers.length; i++) handlers[i] = provider.getValueHandler(ds, null, attrs.get(i));
                    Object[] row = new Object[handlers.length];
                    while (rs.nextRow()) {
                        for (int i = 0; i < handlers.length; i++) {
                            row[i] = handlers[i].fetchValueObject(session, rs, attrs.get(i), i);
                            if (row[i] != null) sink++;
                        }
                        last = row[0];
                        rows++;
                    }
                }
            } finally {
                st.close();
            }
        }
        return rows;
    }
}
