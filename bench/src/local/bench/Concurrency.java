package local.bench;

import org.jkiss.dbeaver.ext.adbc.model.*;
import org.jkiss.dbeaver.model.exec.*;
import org.jkiss.dbeaver.model.runtime.VoidProgressMonitor;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Usage: Concurrency engine dataDir nativeDir [secondsPerCheck]. Uses one AdbcDataSource from several threads, as
 * DBeaver does, and exits with status 1 if any check fails. Needs the wide_100k table from Setup.
 */
public class Concurrency {

    static final int ROWS = 5000;
    static final String QUERY = "SELECT * FROM wide_100k LIMIT " + ROWS;
    /** Runs for minutes on DuckDB. */
    static final String SLOW_QUERY = "SELECT count(*) FROM range(600000000000) t(i) WHERE i % 7 = 3";
    static boolean failed;

    public static void main(String[] args) throws Exception {
        Engines e = Engines.of(args[0], Path.of(args[1]), Path.of(args[2]));
        double seconds = args.length > 3 ? Double.parseDouble(args[3]) : 3;

        // A new data source per round, so that every round reads the navigator objects instead of using the cache
        race("query while metadata loads", seconds, () -> {
            try (Source s = new Source(e)) {
                together(() -> query(s.ds, QUERY, ROWS), () -> metadata(s.ds));
            }
        });
        try (Source s = new Source(e)) {
            race("two SQL editors", seconds, () -> together(() -> query(s.ds, QUERY, ROWS), () -> query(s.ds, QUERY, ROWS)));
        }
        check("metadata and query on the thread that holds an open result", () -> {
            try (Source s = new Source(e); DBCSession session = session(s.ds, DBeaverHarness.MONITOR)) {
                DBCStatement st = execute(session, QUERY);
                try (DBCResultSet rs = st.openResultSet()) {
                    int rows = 0;
                    while (rs.nextRow()) {
                        if (++rows == 10) {
                            metadata(s.ds);
                            query(s.ds, QUERY, ROWS);
                        }
                    }
                    expect(ROWS, rows);
                }
                st.close();
            }
        });
        check("query after a partly fetched, closed result", () -> {
            try (Source s = new Source(e)) {
                try (DBCSession session = session(s.ds, DBeaverHarness.MONITOR)) {
                    DBCStatement st = execute(session, "SELECT * FROM wide_100k");
                    try (DBCResultSet rs = st.openResultSet()) {
                        expect(1, rs.nextRow() ? 1 : 0);
                    }
                    st.close();
                }
                query(s.ds, QUERY, ROWS);
            }
        });
        check("overlapping results keep their own rows", () -> {
            try (Source s = new Source(e)) {
                overlap(s.ds, e.name().equals("duckdb") ? "SELECT %si FROM range(1, 300001) t(i) ORDER BY i"
                    : "WITH RECURSIVE t(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM t WHERE i<300000) SELECT %si FROM t");
            }
        });
        if (e.name().equals("sqlite")) { // its ADBC driver does not implement cancel
            check("say that a running query cannot be cancelled", () -> cancelUnsupported(e));
            check("disconnect during a query that cannot be cancelled", () -> closeDuringQuery(e));
        } else {
            check("cancel a running query", () -> cancelRunning(e));
            check("cancel a waiting query without stopping the running one", () -> cancelOther(e, false));
            check("cancel an idle query without stopping the running one", () -> cancelOther(e, true));
            check("cancel a query while metadata waits for its result", () -> limited(() -> cancelUnread(e, false)));
            check("cancel a query while another query waits for its result", () -> limited(() -> cancelUnread(e, true)));
            check("cancel a query that waits for another one's result", () -> limited(() -> cancelWaitingForResult(e)));
            check("cancel and close an unread result", () -> limited(() -> cancelThenClose(e)));
        }
        check("disconnect while a result is read", () -> closeWhileReading(() -> DBeaverHarness.open(e.harnessParams(), e.dbPath()),
            "SELECT * FROM wide_100k", 100000, 20));
        System.exit(failed ? 1 : 0);
    }

    /**
     * Reads a result while other queries with the same column type start, and checks every value: a driver that streams
     * one result at a time can return the rows of another query without an error.
     *
     * @param sql returns 1, 2, ... 300000 in its first column, or the negative values if %s is a minus sign
     */
    static void overlap(AdbcDataSource ds, String sql) throws Exception {
        try (DBCSession session = session(ds, DBeaverHarness.MONITOR)) {
            DBCStatement st = execute(session, sql.formatted(""));
            try (DBCResultSet rs = st.openResultSet()) {
                int row = 0, wrong = 0;
                while (rs.nextRow()) {
                    if (((Number) rs.getAttributeValue(0)).longValue() != ++row) wrong++;
                    if (row == 10 || row == 100000) {
                        DBCStatement other = execute(session, sql.formatted("-"));
                        try (DBCResultSet otherRs = other.openResultSet()) {
                            for (int i = 1; i <= 3000 && otherRs.nextRow(); i++) {
                                if (((Number) otherRs.getAttributeValue(0)).longValue() != -i) wrong++;
                            }
                        }
                        other.close();
                    }
                }
                if (wrong > 0) throw new IllegalStateException(wrong + " wrong values");
                expect(300000, row);
            }
            st.close();
        }
    }

    /** Cancel must fail with a clear message while a query runs, and do nothing between batches of rows. */
    /** Closes the data source while another thread reads a result. That must end with an error or all rows, not end Java. */
    static void closeWhileReading(Callable<AdbcDataSource> open, String sql, int expectedRows, int rounds) throws Exception {
        Random random = new Random(1);
        long slowest = 0;
        int errors = 0;
        for (int i = 0; i < rounds; i++) {
            AdbcDataSource ds = open.call();
            CountDownLatch started = new CountDownLatch(1);
            Future<Integer> reader = POOL.submit(() -> {
                int rows = 0;
                try (DBCSession session = session(ds, DBeaverHarness.MONITOR)) {
                    DBCStatement st = execute(session, sql);
                    started.countDown();
                    try (DBCResultSet rs = st.openResultSet()) {
                        for (; rs.nextRow(); rows++) rs.getAttributeValue(1);
                    } finally {
                        st.close();
                    }
                } finally {
                    started.countDown();
                }
                return rows;
            });
            started.await();
            Thread.sleep(random.nextInt(50));
            long start = System.nanoTime();
            ds.close();
            slowest = Math.max(slowest, System.nanoTime() - start);
            try {
                expect(expectedRows, reader.get(60, TimeUnit.SECONDS));
            } catch (ExecutionException ex) {
                errors++;
            }
        }
        System.out.println("  " + errors + " of " + rounds + " results stopped, slowest close " + slowest / 1000000 + " ms");
    }

    /** SQLite goes on with the query. The connection closes after it, in the background. */
    static void closeDuringQuery(Engines e) throws Exception {
        AdbcDataSource ds = DBeaverHarness.open(e.harnessParams(), e.dbPath());
        Future<?> run = POOL.submit(() -> {
            query(ds, "WITH RECURSIVE t(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM t WHERE i<60000000) SELECT count(*) FROM t", 1);
            return null;
        });
        Thread.sleep(500);
        long start = System.nanoTime();
        ds.close();
        System.out.println("  close returned after " + (System.nanoTime() - start) / 1000000 + " ms, query " + (run.isDone() ? "done" : "still running"));
        if (ds.isConnected()) throw new IllegalStateException("still connected");
        try {
            run.get(60, TimeUnit.SECONDS);
        } catch (ExecutionException ex) {
            System.out.println("  " + message(ex));
        }
        Thread.sleep(500); // the thread in the background closes the connection
    }

    static void cancelUnsupported(Engines e) throws Exception {
        try (Source s = new Source(e); DBCSession session = session(s.ds, DBeaverHarness.MONITOR)) {
            DBCStatement st = execute(session, "SELECT * FROM wide_100k");
            try (DBCResultSet rs = st.openResultSet()) {
                expect(1, rs.nextRow() ? 1 : 0);
                st.cancelBlock(DBeaverHarness.MONITOR, null);
            }
            st.close();

            // Runs for some seconds
            DBCStatement slow = session.prepareStatement(DBCStatementType.QUERY,
                "WITH RECURSIVE t(i) AS (SELECT 1 UNION ALL SELECT i+1 FROM t WHERE i<40000000) SELECT count(*) FROM t",
                false, false, false);
            Future<Boolean> run = POOL.submit(slow::executeStatement);
            Thread.sleep(500);
            try {
                slow.cancelBlock(DBeaverHarness.MONITOR, null);
                throw new IllegalStateException("no error for a query that goes on");
            } catch (DBCFeatureNotSupportedException ex) {
                System.out.println("  " + message(ex));
            }
            if (run.isDone()) throw new IllegalStateException("the query had already finished");
            run.get(60, TimeUnit.SECONDS);
            slow.close();
            query(s.ds, QUERY, ROWS);
        }
    }

    /** Cancels a query that would run for minutes; the connection must then be usable. */
    static void cancelRunning(Engines e) throws Exception {
        try (Source s = new Source(e); DBCSession session = session(s.ds, DBeaverHarness.MONITOR)) {
            DBCStatement st = session.prepareStatement(DBCStatementType.QUERY,
                SLOW_QUERY, false, false, false);
            CountDownLatch started = new CountDownLatch(1);
            Future<String> run = POOL.submit(() -> {
                try {
                    started.countDown();
                    st.executeStatement();
                    try (DBCResultSet rs = st.openResultSet()) {
                        rs.nextRow();
                    }
                    return "finished";
                } catch (DBCException ex) {
                    return "cancelled";
                }
            });
            started.await();
            Thread.sleep(500);
            // Both metadata calls wait until the query stops; the second one is cancelled first
            Future<?> metadata = POOL.submit(() -> s.ds.getCatalogs(DBeaverHarness.MONITOR));
            Thread.sleep(300);
            AtomicBoolean cancelled = new AtomicBoolean();
            Future<?> waiting = POOL.submit(() -> s.ds.getCatalogs(monitor(cancelled)));
            Thread.sleep(300);
            System.out.println("  while the query runs: metadata done=" + metadata.isDone() + ", second metadata call done=" + waiting.isDone());
            try {
                if (!waiting.isDone()) {
                    cancelled.set(true);
                    try {
                        waiting.get(2, TimeUnit.SECONDS);
                        throw new IllegalStateException("cancelled metadata call returned a result");
                    } catch (ExecutionException ex) {
                        System.out.println("  cancelled wait: " + message(ex));
                    }
                }
            } finally {
                st.cancelBlock(DBeaverHarness.MONITOR, null);
            }
            String outcome = run.get(5, TimeUnit.SECONDS);
            if (!outcome.equals("cancelled")) throw new IllegalStateException("query " + outcome);
            metadata.get(5, TimeUnit.SECONDS);
            st.close();
            query(s.ds, QUERY, ROWS);
        }
    }

    /**
     * Cancels one session, as DBeaver does, while a slow query runs in another one. The cancelled session is either
     * waiting to start its query or, if idle, has a partly fetched result.
     */
    static void cancelOther(Engines e, boolean idle) throws Exception {
        AtomicBoolean slowCancelled = new AtomicBoolean();
        AtomicBoolean otherCancelled = new AtomicBoolean();
        try (Source s = new Source(e);
             DBCSession slowSession = session(s.ds, monitor(slowCancelled));
             DBCSession otherSession = session(s.ds, monitor(otherCancelled))) {
            DBCStatement other = null;
            DBCResultSet otherResult = null;
            if (idle) {
                other = execute(otherSession, "SELECT * FROM wide_100k");
                otherResult = other.openResultSet();
                expect(1, otherResult.nextRow() ? 1 : 0);
            }
            Future<?> slow = POOL.submit(() -> {
                DBCStatement st = execute(slowSession, SLOW_QUERY);
                try (DBCResultSet rs = st.openResultSet()) {
                    rs.nextRow();
                } finally {
                    st.close();
                }
                return null;
            });
            try {
                Thread.sleep(500);
                Future<DBCStatement> waiting = idle ? null : POOL.submit(() -> execute(otherSession, QUERY));
                Thread.sleep(300);
                if (waiting != null && waiting.isDone()) throw new IllegalStateException("the second query did not wait");
                otherCancelled.set(true);
                ((AdbcSession) otherSession).cancelBlock(DBeaverHarness.MONITOR, null);
                if (waiting != null) {
                    try {
                        waiting.get(2, TimeUnit.SECONDS);
                        throw new IllegalStateException("the cancelled query started");
                    } catch (ExecutionException ex) {
                        System.out.println("  waiting query: " + message(ex));
                    }
                }
                Thread.sleep(500);
                if (slow.isDone()) throw new IllegalStateException("the running query was stopped too");
            } finally {
                slowCancelled.set(true);
                ((AdbcSession) slowSession).cancelBlock(DBeaverHarness.MONITOR, null);
            }
            try {
                slow.get(5, TimeUnit.SECONDS);
                throw new IllegalStateException("the slow query finished");
            } catch (ExecutionException ex) {
                System.out.println("  running query, once cancelled itself: " + message(ex));
            }
            if (idle) {
                otherResult.close();
                other.close();
            }
            query(s.ds, QUERY, ROWS);
        }
    }

    /**
     * Cancels a slow query before its first row is fetched, while metadata or another query already uses the connection.
     * DuckDB then computes the slow query's result first, in the thread of the other call. In DBeaver, the SQL editor's
     * background metadata lookup often gets there first.
     */
    static void cancelUnread(Engines e, boolean query) throws Exception {
        AtomicBoolean cancelled = new AtomicBoolean();
        try (Source s = new Source(e); DBCSession session = session(s.ds, monitor(cancelled))) {
            DBCStatement st = execute(session, SLOW_QUERY);
            DBCResultSet rs = st.openResultSet();
            Future<?> other = POOL.submit(() -> {
                if (query) {
                    query(s.ds, QUERY, ROWS);
                } else {
                    metadata(s.ds);
                }
                return null;
            });
            Thread.sleep(500);
            Future<?> fetch = POOL.submit(() -> {
                try {
                    return rs.nextRow();
                } finally {
                    rs.close();
                    st.close();
                }
            });
            Thread.sleep(300);
            if (other.isDone() || fetch.isDone()) throw new IllegalStateException("the slow query did not run");
            cancelled.set(true);
            st.cancelBlock(DBeaverHarness.MONITOR, null);
            try {
                fetch.get(5, TimeUnit.SECONDS);
                throw new IllegalStateException("the slow query finished");
            } catch (ExecutionException ex) {
                System.out.println("  slow query: " + message(ex));
            }
            other.get(5, TimeUnit.SECONDS);
            query(s.ds, QUERY, ROWS);
        }
    }

    /** Cancels a query that DuckDB has not started because it computes another query's result first. */
    static void cancelWaitingForResult(Engines e) throws Exception {
        AtomicBoolean slowCancelled = new AtomicBoolean();
        AtomicBoolean cancelled = new AtomicBoolean();
        try (Source s = new Source(e);
             DBCSession slowSession = session(s.ds, monitor(slowCancelled));
             DBCSession session = session(s.ds, monitor(cancelled))) {
            DBCStatement slow = execute(slowSession, SLOW_QUERY);
            DBCResultSet rs = slow.openResultSet();
            Future<?> waiting = POOL.submit(() -> execute(session, QUERY));
            Thread.sleep(500);
            cancelled.set(true);
            ((AdbcSession) session).cancelBlock(DBeaverHarness.MONITOR, null);
            Thread.sleep(1000);
            // DuckDB cannot stop waiting without stopping the slow query, so the cancelled query ends after it
            boolean stopped = waiting.isDone();
            slowCancelled.set(true);
            slow.cancelBlock(DBeaverHarness.MONITOR, null);
            rs.close();
            slow.close();
            if (stopped) throw new IllegalStateException("the slow query was stopped too");
            try {
                waiting.get(5, TimeUnit.SECONDS);
                throw new IllegalStateException("the cancelled query started");
            } catch (ExecutionException ex) {
                System.out.println("  waiting query: " + message(ex));
            }
            query(s.ds, QUERY, ROWS);
        }
    }

    /** Closing an unread result makes DuckDB compute it, unless it is interrupted. */
    static void cancelThenClose(Engines e) throws Exception {
        for (boolean metadataFirst : new boolean[]{false, true}) {
            try (Source s = new Source(e); DBCSession session = session(s.ds, DBeaverHarness.MONITOR)) {
                DBCStatement st = execute(session, SLOW_QUERY);
                DBCResultSet rs = st.openResultSet();
                st.cancelBlock(DBeaverHarness.MONITOR, null);
                if (metadataFirst) metadata(s.ds);
                rs.close();
                st.close();
                metadata(s.ds);
                query(s.ds, QUERY, ROWS);
            }
        }
    }

    /** Fails instead of waiting for minutes if a slow query is not stopped. */
    static void limited(Task task) throws Exception {
        try {
            POOL.submit(() -> {
                task.run();
                return null;
            }).get(15, TimeUnit.SECONDS);
        } catch (TimeoutException ex) {
            throw new IllegalStateException("the slow query was not stopped");
        }
    }

    static VoidProgressMonitor monitor(AtomicBoolean cancelled) {
        return new VoidProgressMonitor() {
            @Override
            public boolean isCanceled() {
                return cancelled.get();
            }
        };
    }

    static final ExecutorService POOL = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r);
        t.setDaemon(true);
        return t;
    });

    interface Task {
        void run() throws Exception;
    }

    record Source(AdbcDataSource ds) implements AutoCloseable {
        Source(Engines e) throws Exception {
            this(DBeaverHarness.open(e.harnessParams(), e.dbPath()));
        }

        @Override
        public void close() {
            ds.close();
        }
    }

    /** Runs both tasks from a common start and waits for both before reporting the first error. */
    /** Shows where the threads that use the plugin are, to find out why one does not end. */
    static void printStacks() {
        Thread.getAllStackTraces().forEach((thread, stack) -> {
            if (Arrays.stream(stack).anyMatch(e -> e.getClassName().contains(".adbc."))) {
                System.out.println("  " + thread.getName() + " " + thread.getState());
                for (StackTraceElement e : stack) System.out.println("    " + e);
            }
        });
    }

    static void together(Task a, Task b) throws Exception {
        CyclicBarrier start = new CyclicBarrier(2);
        List<Future<?>> futures = new ArrayList<>();
        for (Task t : List.of(a, b)) {
            futures.add(POOL.submit(() -> {
                start.await();
                t.run();
                return null;
            }));
        }
        Exception first = null;
        for (Future<?> f : futures) {
            try {
                f.get(30, TimeUnit.SECONDS);
            } catch (Exception ex) {
                if (ex instanceof TimeoutException) printStacks();
                if (first == null) first = ex;
            }
        }
        if (first != null) throw first;
    }

    static void race(String name, double seconds, Task round) {
        int rounds = 0, failures = 0;
        String error = null;
        for (long end = System.nanoTime() + (long) (seconds * 1e9); System.nanoTime() < end; rounds++) {
            try {
                round.run();
            } catch (Exception ex) {
                failures++;
                if (error == null) error = message(ex);
            }
        }
        report(name, failures == 0, failures + " of " + rounds + " rounds failed" + (error == null ? "" : ": " + error));
    }

    static void check(String name, Task task) {
        try {
            task.run();
            report(name, true, "ok");
        } catch (Exception ex) {
            report(name, false, message(ex));
        }
    }

    static void report(String name, boolean ok, String detail) {
        failed |= !ok;
        System.out.println((ok ? "PASS " : "FAIL ") + name + " (" + detail + ")");
    }

    static String message(Throwable t) {
        while (t.getCause() != null) t = t.getCause();
        return t.getClass().getSimpleName() + ": " + String.valueOf(t.getMessage()).lines().findFirst().orElse("");
    }

    static void metadata(AdbcDataSource ds) throws Exception {
        for (AdbcCatalog c : ds.getCatalogs(DBeaverHarness.MONITOR)) {
            for (AdbcSchema s : c.getSchemas(DBeaverHarness.MONITOR)) {
                for (AdbcTable t : s.getTables(DBeaverHarness.MONITOR)) {
                    if (t.getName().equals("wide_100k")) {
                        expect(11, t.getAttributes(DBeaverHarness.MONITOR).size());
                        return;
                    }
                }
            }
        }
        throw new IllegalStateException("wide_100k not found");
    }

    static void query(AdbcDataSource ds, String sql, int expectedRows) throws Exception {
        try (DBCSession session = session(ds, DBeaverHarness.MONITOR)) {
            DBCStatement st = execute(session, sql);
            int rows = 0;
            try (DBCResultSet rs = st.openResultSet()) {
                while (rs.nextRow()) rows++;
            }
            st.close();
            expect(expectedRows, rows);
        }
    }

    static DBCSession session(AdbcDataSource ds, VoidProgressMonitor monitor) {
        return ds.openSession(monitor, DBCExecutionPurpose.USER, "");
    }

    static DBCStatement execute(DBCSession session, String sql) throws Exception {
        DBCStatement st = session.prepareStatement(DBCStatementType.QUERY, sql, false, false, false);
        try {
            st.executeStatement();
            return st;
        } catch (Exception ex) {
            st.close();
            throw ex;
        }
    }

    static void expect(int expected, int actual) {
        if (expected != actual) throw new IllegalStateException("expected " + expected + ", got " + actual);
    }
}
