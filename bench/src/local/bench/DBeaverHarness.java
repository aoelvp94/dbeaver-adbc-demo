package local.bench;

import org.jkiss.dbeaver.ext.adbc.AdbcConstants;
import org.jkiss.dbeaver.ext.adbc.model.AdbcDataSource;
import org.jkiss.dbeaver.ext.adbc.model.AdbcValueHandlerProvider;
import org.jkiss.dbeaver.model.DBPDataSourceContainer;
import org.jkiss.dbeaver.model.connection.DBPConnectionConfiguration;
import org.jkiss.dbeaver.model.connection.DBPDriver;
import org.jkiss.dbeaver.model.data.DBDRegistry;
import org.jkiss.dbeaver.model.preferences.DBPPreferenceStore;
import org.jkiss.dbeaver.model.qm.QMExecutionHandler;
import org.jkiss.dbeaver.model.qm.QMUtils;
import org.jkiss.dbeaver.model.runtime.VoidProgressMonitor;
import org.jkiss.dbeaver.model.app.DBPPlatform;
import org.jkiss.dbeaver.runtime.DBWorkbench;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.util.Map;

/**
 * Runs the plugin's data source outside OSGi: DBeaver platform services are replaced with no-op proxies.
 */
public final class DBeaverHarness {

    static {
        try {
            Field f = QMUtils.class.getDeclaredField("defaultHandler");
            f.setAccessible(true);
            f.set(null, noop(QMExecutionHandler.class, Map.of()));
            // The plugin's value handlers, which plugin.xml registers for all types
            DBDRegistry registry = noop(DBDRegistry.class, Map.of("getValueHandlerProvider", new AdbcValueHandlerProvider()));
            DBPPlatform platform = noop(DBPPlatform.class, Map.of("getValueHandlerRegistry", registry));
            Field field;
            Object value;
            try {
                field = DBWorkbench.class.getDeclaredField("platform");
                value = platform;
            } catch (NoSuchFieldException e) { // DBeaver 26.0
                field = DBWorkbench.class.getDeclaredField("applicationWorkbench");
                value = noop(field.getType(), Map.of("getPlatform", platform));
            }
            field.setAccessible(true);
            field.set(null, value);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The stock monitor asks the DBeaver platform, which is not running here, whether it is shutting down. */
    public static final VoidProgressMonitor MONITOR = new VoidProgressMonitor() {
        @Override
        public boolean isCanceled() {
            return false;
        }
    };

    public static AdbcDataSource open(Map<String, String> driverParams, String database) throws Exception {
        return open(driverParams, database, false);
    }

    /** @param embedded what the driver's "embedded" flag says; plugin.xml sets it for DuckDB and SQLite, not for custom drivers */
    public static AdbcDataSource open(Map<String, String> driverParams, String database, boolean embedded) throws Exception {
        DBPConnectionConfiguration cfg = new DBPConnectionConfiguration();
        cfg.setDatabaseName(database);
        if (System.getenv("DBUSER") != null) {
            cfg.setUserName(System.getenv("DBUSER"));
            cfg.setUserPassword(System.getenv("DBPASS"));
        }
        if (System.getenv("DBPROPERTY") != null) { // a driver property, as name=value
            String[] property = System.getenv("DBPROPERTY").split("=", 2);
            cfg.setProperty(property[0], property[1]);
        }
        DBPDriver driver = (DBPDriver) Proxy.newProxyInstance(DBeaverHarness.class.getClassLoader(), new Class[]{DBPDriver.class},
            (p, m, a) -> switch (m.getName()) {
                case "getDriverParameter" -> driverParams.get((String) a[0]);
                case "getName", "getId" -> "adbc-harness";
                case "isEmbedded" -> embedded;
                default -> defaultValue(m.getReturnType());
            });
        DBPPreferenceStore preferences = noop(DBPPreferenceStore.class, Map.of());
        DBPDataSourceContainer container = (DBPDataSourceContainer) Proxy.newProxyInstance(DBeaverHarness.class.getClassLoader(), new Class[]{DBPDataSourceContainer.class},
            (p, m, a) -> switch (m.getName()) {
                case "getDriver" -> driver;
                case "getPreferenceStore" -> preferences;
                case "getActualConnectionConfiguration", "getConnectionConfiguration" -> cfg;
                case "getName", "getId" -> "adbc-harness";
                case "hashCode" -> System.identityHashCode(p);
                case "equals" -> p == a[0];
                case "toString" -> "adbc-harness";
                default -> defaultValue(m.getReturnType());
            });
        AdbcDataSource ds = new AdbcDataSource(container);
        ds.initialize(MONITOR);
        return ds;
    }

    public static Map<String, String> params(String driverLib, String entrypoint, String dbOption) {
        return entrypoint == null
            ? Map.of(AdbcConstants.PARAM_DRIVER, driverLib, AdbcConstants.PARAM_DATABASE_OPTION, dbOption)
            : Map.of(AdbcConstants.PARAM_DRIVER, driverLib, AdbcConstants.PARAM_ENTRYPOINT, entrypoint, AdbcConstants.PARAM_DATABASE_OPTION, dbOption);
    }

    @SuppressWarnings("unchecked")
    private static <T> T noop(Class<T> type, Map<String, Object> returns) {
        InvocationHandler h = (p, m, a) -> returns.containsKey(m.getName()) ? returns.get(m.getName()) : defaultValue(m.getReturnType());
        return (T) Proxy.newProxyInstance(DBeaverHarness.class.getClassLoader(), new Class[]{type}, h);
    }

    static Object defaultValue(Class<?> t) {
        if (!t.isPrimitive() || t == void.class) return null;
        if (t == boolean.class) return false;
        if (t == long.class) return 0L;
        if (t == int.class) return 0;
        if (t == double.class) return 0d;
        if (t == float.class) return 0f;
        if (t == short.class) return (short) 0;
        if (t == byte.class) return (byte) 0;
        return '\0';
    }
}
