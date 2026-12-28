package local.bench;

import org.jkiss.dbeaver.ext.adbc.model.AdbcDataSource;
import org.jkiss.dbeaver.model.exec.*;
import org.jkiss.dbeaver.model.struct.DBSDataContainer;
import org.jkiss.dbeaver.tools.transfer.IDataTransferConsumer;
import org.jkiss.dbeaver.tools.transfer.database.DatabaseProducerSettings;
import org.jkiss.dbeaver.tools.transfer.database.DatabaseTransferProducer;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * Usage: IsolatedContext engine dataDir nativeDir. Checks that closing an isolated execution context, as DBeaver's export
 * and SQL editors do, leaves the data source connected. Exits with status 1 if any check fails. Needs wide_100k from Setup.
 */
public class IsolatedContext {

    static final int ROWS = 5000;
    static final String QUERY = "SELECT * FROM wide_100k LIMIT " + ROWS;

    interface Check {
        void run(AdbcDataSource ds) throws Exception;
    }

    public static void main(String[] args) throws Exception {
        Engines e = Engines.of(args[0], Path.of(args[1]), Path.of(args[2]));

        // DBeaver's own export code, with its default settings ("open new connections" is on)
        check("export, driver marked embedded (adbc_duckdb, adbc_sqlite)", e, e.dbPath(), true, ds -> export(ds, QUERY));
        check("export, driver not marked embedded (adbc_custom)", e, e.dbPath(), false, ds -> export(ds, QUERY));
        check("open and close an isolated context (SQL editor)", e, e.dbPath(), true, ds -> {
            DBCExecutionContext editor = isolated(ds);
            expect(ROWS, rows(editor, QUERY));
            editor.close();
            expect(false, editor.isConnected());
        });
        check("closing one isolated context leaves another one open", e, e.dbPath(), true, ds -> {
            DBCExecutionContext first = isolated(ds);
            DBCExecutionContext second = isolated(ds);
            first.close();
            first.close();
            expect(true, second.isConnected());
            expect(ROWS, rows(second, QUERY));
            second.close();
        });
        check("a result stays readable while an isolated context closes", e, e.dbPath(), true, ds -> {
            try (DBCSession session = Concurrency.session(ds, DBeaverHarness.MONITOR)) {
                DBCStatement st = Concurrency.execute(session, QUERY);
                try (DBCResultSet rs = st.openResultSet()) {
                    int rows = 0;
                    while (rs.nextRow()) {
                        if (++rows == 10) isolated(ds).close();
                    }
                    expect(ROWS, rows);
                }
                st.close();
            }
        });
        // A second native connection would not see either of these
        check("isolated context sees temporary tables", e, e.dbPath(), false, ds -> {
            rows(ds, "CREATE TEMP TABLE isolated_check AS SELECT 1 AS x");
            export(ds, "SELECT * FROM isolated_check", 1);
        });
        check("isolated context sees an in-memory database", e, ":memory:", false, ds -> {
            rows(ds, "CREATE TABLE isolated_check AS SELECT 1 AS x");
            export(ds, "SELECT * FROM isolated_check", 1);
        });
        report("closing the data source closes its isolated contexts", () -> {
            AdbcDataSource ds = DBeaverHarness.open(e.harnessParams(), e.dbPath());
            DBCExecutionContext context = isolated(ds);
            expect(true, Arrays.asList(ds.getAllContexts()).contains(context));
            ds.close();
            expect(false, context.isConnected());
            expect(1, ds.getAllContexts().length);
            context.close();
        });
        System.exit(Concurrency.failed ? 1 : 0);
    }

    /** Runs the check on a new data source, which must still be connected and usable afterwards. */
    static void check(String name, Engines e, String database, boolean embedded, Check check) {
        report(name, () -> {
            AdbcDataSource ds = DBeaverHarness.open(e.harnessParams(), database, embedded);
            try {
                check.run(ds);
                if (!ds.isConnected()) throw new IllegalStateException("the data source was disconnected");
                expect(1, rows(ds, "SELECT 1"));
                expect(1, ds.getAllContexts().length);
            } finally {
                ds.close();
            }
        });
    }

    static void report(String name, Concurrency.Task task) {
        Concurrency.check(name, task);
    }

    static DBCExecutionContext isolated(AdbcDataSource ds) throws Exception {
        return ds.openIsolatedContext(DBeaverHarness.MONITOR, "test", ds);
    }

    static void export(AdbcDataSource ds, String sql) throws Exception {
        export(ds, sql, ROWS);
    }

    /** Exports the query with DatabaseTransferProducer; the data container only runs the query and counts its rows. */
    static void export(AdbcDataSource ds, String sql, int expectedRows) throws Exception {
        int[] rows = {-1};
        DBSDataContainer container = proxy(DBSDataContainer.class, (method, args) -> switch (method.getName()) {
            case "getDataSource", "getParentObject" -> ds;
            case "getName" -> "query";
            case "getSupportedFeatures" -> new String[0];
            case "isFeatureSupported" -> false;
            case "readData" -> {
                rows[0] = rows(((DBCSession) args[1]).getExecutionContext(), sql);
                yield new DBCStatistics();
            }
            default -> DBeaverHarness.defaultValue(method.getReturnType());
        });
        IDataTransferConsumer<?, ?> consumer = proxy(IDataTransferConsumer.class,
            (method, args) -> DBeaverHarness.defaultValue(method.getReturnType()));
        // DBeaver 26.0 has no last parameter
        Method transfer = Arrays.stream(DatabaseTransferProducer.class.getMethods())
            .filter(m -> m.getName().equals("transferData") && !m.isBridge()).findFirst().orElseThrow();
        Object[] args = {DBeaverHarness.MONITOR, consumer, null, new DatabaseProducerSettings(), null, -1};
        try {
            transfer.invoke(new DatabaseTransferProducer(container), Arrays.copyOf(args, transfer.getParameterCount()));
        } catch (InvocationTargetException ex) {
            throw ex.getTargetException() instanceof Exception cause ? cause : ex;
        }
        expect(expectedRows, rows[0]);
    }

    static int rows(DBCExecutionContext context, String sql) throws Exception {
        try (DBCSession session = context.openSession(DBeaverHarness.MONITOR, DBCExecutionPurpose.USER, "")) {
            expect(context, session.getExecutionContext());
            DBCStatement st = Concurrency.execute(session, sql);
            int rows = 0;
            try (DBCResultSet rs = st.openResultSet()) {
                while (rs != null && rs.nextRow()) rows++;
            }
            st.close();
            return rows;
        }
    }

    interface Handler {
        Object invoke(Method method, Object[] args) throws Exception;
    }

    @SuppressWarnings("unchecked")
    static <T> T proxy(Class<T> type, Handler handler) {
        return (T) Proxy.newProxyInstance(IsolatedContext.class.getClassLoader(), new Class[]{type}, (p, m, a) -> {
            try {
                return handler.invoke(m, a);
            } catch (InvocationTargetException ex) {
                throw ex.getTargetException();
            }
        });
    }

    static void expect(Object expected, Object actual) {
        if (!expected.equals(actual)) throw new IllegalStateException("expected " + expected + ", got " + actual);
    }
}
