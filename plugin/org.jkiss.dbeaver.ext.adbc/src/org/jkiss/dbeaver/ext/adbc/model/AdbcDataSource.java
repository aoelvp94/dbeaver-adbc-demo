/*
 * DBeaver - Universal Database Manager
 * Copyright (C) 2010-2026 DBeaver Corp and others
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.jkiss.dbeaver.ext.adbc.model;

import org.apache.arrow.adbc.core.AdbcConnection;
import org.apache.arrow.adbc.core.AdbcException;
import org.apache.arrow.adbc.core.AdbcStatusCode;
import org.apache.arrow.vector.types.pojo.Field;
import org.jkiss.code.NotNull;
import org.jkiss.code.Nullable;
import org.jkiss.dbeaver.DBException;
import org.jkiss.dbeaver.Log;
import org.jkiss.dbeaver.ext.adbc.AdbcConstants;
import org.jkiss.dbeaver.ext.adbc.arrow.AdbcNativeConnection;
import org.jkiss.dbeaver.ext.adbc.arrow.AdbcObjects;
import org.jkiss.dbeaver.ext.adbc.arrow.SqlServerQuery;
import org.jkiss.dbeaver.model.DBPDataSourceContainer;
import org.jkiss.dbeaver.model.DBPDataSourceInfo;
import org.jkiss.dbeaver.model.DBPExclusiveResource;
import org.jkiss.dbeaver.model.connection.DBPConnectionConfiguration;
import org.jkiss.dbeaver.model.connection.DBPDriver;
import org.jkiss.dbeaver.model.exec.*;
import org.jkiss.dbeaver.model.impl.AbstractDataSource;
import org.jkiss.dbeaver.model.impl.AbstractExecutionContext;
import org.jkiss.dbeaver.model.impl.SimpleExclusiveLock;
import org.jkiss.dbeaver.model.meta.Association;
import org.jkiss.dbeaver.model.net.DBWHandlerConfiguration;
import org.jkiss.dbeaver.model.net.DBWHandlerType;
import org.jkiss.dbeaver.model.qm.QMUtils;
import org.jkiss.dbeaver.model.runtime.DBRProgressMonitor;
import org.jkiss.dbeaver.model.sql.SQLDialect;
import org.jkiss.dbeaver.model.struct.DBSInstance;
import org.jkiss.dbeaver.model.struct.DBSObject;
import org.jkiss.dbeaver.model.struct.DBSObjectContainer;
import org.jkiss.utils.CommonUtils;

import java.io.File;
import java.io.IOException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Data source backed by a native ADBC driver loaded through the Arrow ADBC JNI driver manager.
 * It is its own default execution context. All contexts, including isolated ones, share a single ADBC connection.
 */
public class AdbcDataSource extends AbstractDataSource implements DBSInstance, DBCExecutionContext, DBSObjectContainer {

    private static final Log log = Log.getLog(AdbcDataSource.class);
    private static final Pattern REDSHIFT_URI = Pattern.compile("redshift://", Pattern.CASE_INSENSITIVE);
    private static final Pattern POSTGRESQL_URI = Pattern.compile("postgres(?:ql)?://");
    private static final Pattern DATABRICKS_URI = Pattern.compile("databricks://");
    private static final Pattern BIGQUERY_URI = Pattern.compile("bigquery://");
    private static final Pattern BIGQUERY_DATASET = Pattern.compile("[?&]DatasetId=[^&]");
    private static final int EWKB_SYSTEM = 0x20000000;
    // Every SQL Server database has these
    private static final Set<String> SQL_SERVER_SCHEMAS = Set.of(
        "INFORMATION_SCHEMA", "guest", "sys", "db_accessadmin", "db_backupoperator", "db_datareader", "db_datawriter",
        "db_ddladmin", "db_denydatareader", "db_denydatawriter", "db_owner", "db_securityadmin");
    private static final Pattern SQL_SERVER_URI = Pattern.compile(
        "(?<start>(?:mssql|sqlserver)://)(?:(?<user>[^:@/?]*)(?::(?<password>[^@/?]*))?@)?(?<rest>.*)", Pattern.CASE_INSENSITIVE);
    private static final Pattern SNOWFLAKE_URI = Pattern.compile("(?<start>snowflake://)(?:(?<user>[^:@/?]*)(?::(?<password>[^@/?]*))?@)?(?<rest>.*)");
    private static final Pattern DRIVER_NAME = Pattern.compile("[\\w-]+");
    private static final Pattern MANIFEST_FOUND = Pattern.compile("^\\s*found .+ but:", Pattern.MULTILINE);
    private static final Pattern DATABRICKS_LOGIN = Pattern.compile("@|[?&](?:authType|accessToken|clientI[dD])=");
    // Other parameters than these have no option of the same name
    private static final Pattern DATABRICKS_PARTS = Pattern.compile(
        "databricks://(?<host>[^/:?]+)(?::(?<port>\\d+))?(?<path>/[^?]*)(?:\\?(?<query>(?:catalog|schema)=[^&]*(?:&(?:catalog|schema)=[^&]*)*))?");
    private static final long LOCK_POLL_MS = 100;
    private static final long CANCEL_WAIT_MS = 1000;
    private static final long CLOSE_WAIT_MS = 5000;

    /**
     * Native calls on the shared ADBC connection.
     */
    @FunctionalInterface
    interface ConnectionCall<T> {
        T run(@NotNull AdbcConnection connection) throws Exception;
    }

    private volatile SQLDialect dialect = new AdbcDialect();
    private final long id = AbstractExecutionContext.generateContextId();
    private final DBPExclusiveResource exclusiveLock = new SimpleExclusiveLock();
    // Fair, so that a long fetch, which takes it once per batch, does not starve other threads
    private final ReentrantLock connectionLock = new ReentrantLock(true);
    // Guards changes of the three fields below, and cancelling
    private final Object statementLock = new Object();
    // Statement whose own query or fetch runs in the native call in progress
    private volatile AdbcStatement runningStatement;
    // Statement with an open result that the driver may not have computed completely
    private volatile AdbcStatement unfinishedStatement;
    private boolean unfinishedInterrupted;
    private final List<AdbcIsolatedContext> isolatedContexts = new CopyOnWriteArrayList<>();
    // Results whose memory belongs to the connection
    private final Set<AdbcBatches> openResults = ConcurrentHashMap.newKeySet();
    // Two threads must not release native objects of the connection at once
    private final Object releaseLock = new Object();
    private volatile AdbcNativeConnection connection;
    private volatile boolean closing;
    private AdbcDataSourceInfo info;
    private volatile List<AdbcCatalog> catalogs;

    public AdbcDataSource(@NotNull DBPDataSourceContainer container) {
        super(container);
        QMUtils.getDefaultHandler().handleContextOpen(this, false);
    }

    @Nullable
    public static String resolveParameter(
        @NotNull DBPDriver driver,
        @NotNull DBPConnectionConfiguration connectionInfo,
        @NotNull String name
    ) {
        String value = connectionInfo.getProviderProperty(name);
        if (CommonUtils.isEmpty(value)) {
            value = connectionInfo.getProperty(name);
        }
        if (CommonUtils.isEmpty(value)) {
            value = CommonUtils.toString(driver.getDriverParameter(name), null);
        }
        return value;
    }

    /** What to do if the driver is not on this computer, to put before the long message of the driver manager, or an empty text. */
    @NotNull
    static String describeMissingDriver(@NotNull String driver, @NotNull String reason) {
        if (DRIVER_NAME.matcher(driver).matches()) {
            // The manager lists where it searched if it could not load a driver with this name
            if (!reason.contains("searched these paths for manifests")) {
                return "";
            }
            boolean found = MANIFEST_FOUND.matcher(reason).find(); // but its library is missing or for another system
            return "The ADBC driver '" + driver
                + (found ? "' is installed but could not be loaded. Install it again" : "' is not installed. Install it")
                + ", for example with \"dbc install " + driver
                + "\" (https://docs.columnar.tech/dbc/), or choose the library file in the connection settings.\n\n";
        }
        File file = new File(driver);
        return !file.isAbsolute() || file.exists() ? "" : "The ADBC driver library '" + driver + "' does not exist.\n\n";
    }

    /** The Redshift driver connects without encryption if the encrypted connection fails, unless the URI has an sslmode. */
    @NotNull
    static String requireEncryption(@NotNull String uri) {
        int query = uri.indexOf('?');
        if (query >= 0 && uri.substring(query).matches(".*[?&]sslmode=.*")) {
            return uri;
        }
        return uri + (query < 0 ? "?" : uri.endsWith("?") || uri.endsWith("&") ? "" : "&") + "sslmode=require";
    }

    /** The driver asks for packets of 4 KB. The server allows up to 16383 bytes on an encrypted connection. */
    @NotNull
    private static String enlargeSqlServerPackets(@NotNull String uri) {
        return Pattern.compile("[?&]packet(?: |\\+|%20)size=", Pattern.CASE_INSENSITIVE).matcher(uri).find() ? uri
            : uri + (uri.indexOf('?') < 0 ? "?" : uri.endsWith("?") || uri.endsWith("&") ? "" : "&") + "packet+size=16383";
    }

    /**
     * By default, the SQL Server driver encrypts only the login. This encrypts everything, unless the URI has the setting, and
     * accepts the certificate that a server makes for itself, as the driver does.
     */
    @NotNull
    static String encryptSqlServer(@NotNull String uri) {
        uri = enlargeSqlServerPackets(uri);
        if (Pattern.compile("[?&]encrypt=", Pattern.CASE_INSENSITIVE).matcher(uri).find()) {
            return uri;
        }
        String result = uri + (uri.indexOf('?') < 0 ? "?" : uri.endsWith("?") || uri.endsWith("&") ? "" : "&") + "encrypt=true";
        return Pattern.compile("[?&]trustservercertificate=", Pattern.CASE_INSENSITIVE).matcher(uri).find()
            ? result : result + "&TrustServerCertificate=true";
    }

    @Override
    public void initialize(@NotNull DBRProgressMonitor monitor) throws DBException {
        DBPConnectionConfiguration connectionInfo = container.getActualConnectionConfiguration();
        DBPDriver driver = container.getDriver();
        String driverLib = resolveParameter(driver, connectionInfo, AdbcConstants.PARAM_DRIVER);
        if (CommonUtils.isEmpty(driverLib)) {
            throw new DBException("ADBC driver library is not specified (" + AdbcConstants.PARAM_DRIVER + ")");
        }
        String entrypoint = resolveParameter(driver, connectionInfo, AdbcConstants.PARAM_ENTRYPOINT);
        String databaseOption = CommonUtils.notEmpty(
            resolveParameter(driver, connectionInfo, AdbcConstants.PARAM_DATABASE_OPTION));
        if (databaseOption.isEmpty()) {
            databaseOption = AdbcConstants.DEFAULT_DATABASE_OPTION;
        }
        Map<String, String> options = new LinkedHashMap<>();
        connectionInfo.getProperties().forEach((key, value) -> {
            if (!AdbcConstants.PARAMS.contains(key)) {
                options.put(key, value);
            }
        });
        String database = CommonUtils.notEmpty(connectionInfo.getDatabaseName());
        if (!driver.isEmbedded()) {
            database = applyNetworkHandlers(database, connectionInfo);
        }
        String user = CommonUtils.notEmpty(connectionInfo.getUserName());
        String password = CommonUtils.notEmpty(connectionInfo.getUserPassword());
        if (POSTGRESQL_URI.matcher(database).lookingAt()) {
            database = addCredentials(database, user, password);
        } else if (DATABRICKS_URI.matcher(database).lookingAt()) {
            database = addDatabricksLogin(database, password, options);
            dialect = new AdbcDatabricksDialect("Databricks");
        } else if (SNOWFLAKE_URI.matcher(database).lookingAt()) {
            database = addLogin(SNOWFLAKE_URI, database, user, password);
            dialect = new AdbcBackslashDialect("Snowflake");
            // With nanoseconds, the default, years before 1677 and after 2262 silently become other dates
            options.putIfAbsent("adbc.snowflake.sql.client_option.max_timestamp_precision", "microseconds");
        } else if (SQL_SERVER_URI.matcher(database).lookingAt()) {
            database = encryptSqlServer(addLogin(SQL_SERVER_URI, database, user, password));
        } else if (BIGQUERY_URI.matcher(database).lookingAt()) {
            database = addBigQueryDataset(database); // the login is in the URI or on the computer, not a user and password
            dialect = new AdbcDatabricksDialect("BigQuery");
            // Small results come with the answer, in about 0.5 s instead of 2 to 3. For others BigQuery creates a job, as without it
            options.putIfAbsent("bigquery.query.job_creation_mode", "optional");
        } else {
            if (!user.isEmpty()) {
                options.put("username", user);
            }
            if (!password.isEmpty()) {
                options.put("password", password);
            }
            if (REDSHIFT_URI.matcher(database).lookingAt()) {
                database = requireEncryption(database);
            }
        }
        if (!database.isEmpty()) {
            options.put(databaseOption, database);
        }
        try {
            connection = AdbcNativeConnection.open(driverLib, entrypoint, options);
        } catch (Throwable e) {
            String reason = CommonUtils.toString(e.getMessage(), e.getClass().getSimpleName());
            String secret = encode(password);
            boolean exposed = !secret.isEmpty() && reason.contains(secret); // libpq quotes a URI that it can't parse
            throw new DBException(
                describeMissingDriver(driverLib, reason)
                    + "Can't connect with ADBC driver '" + driverLib + "': " + (exposed ? reason.replace(secret, "***") : reason),
                exposed ? null : e);
        }
        if (connection.isSparkThrift()) {
            close();
            throw new DBException(
                "The Spark ADBC driver returns at most 65536 rows over Thrift, without an error. Connect with Spark Connect instead (api=connect).");
        }
        info = new AdbcDataSourceInfo(driverLib, connection.getProductName(), connection.getProductVersion(), connection.isEditable());
        if (connection.isMySQL()) {
            dialect = new AdbcMySQLDialect();
        } else if (connection.isRedshift()) {
            dialect = new AdbcBackslashDialect("Redshift");
        } else if (connection.isClickHouse()) {
            dialect = new AdbcClickHouseDialect();
        } else if (connection.isTrino()) {
            dialect = new AdbcTrinoDialect();
        } else if (connection.isSqlServer()) {
            dialect = new AdbcSqlServerDialect();
        } else if (connection.isSpark()) {
            dialect = new AdbcDatabricksDialect("Spark");
        } else if ("Apache DataFusion".equals(connection.getProductName())) {
            dialect = new AdbcDataFusionDialect();
        }
    }

    /**
     * Has the driver connect to the local end of a tunnel that DBeaver has opened. A proxy works only for Java code, so
     * with one the driver would connect past it without a word.
     */
    @NotNull
    static String applyNetworkHandlers(@NotNull String uri, @NotNull DBPConnectionConfiguration connectionInfo) throws DBException {
        String result = uri;
        for (DBWHandlerConfiguration handler : connectionInfo.getHandlers()) {
            if (!handler.isEnabled()) {
                continue;
            }
            if (handler.getType() == DBWHandlerType.PROXY) {
                throw new DBException("ADBC drivers do not use the proxy of the connection settings. Turn it off to connect directly.");
            }
            if (handler.getType() == DBWHandlerType.TUNNEL) {
                if (AdbcServerAddress.of(uri) == null) {
                    throw new DBException("A tunnel needs a database URI with one server and its port");
                }
                result = new AdbcServerAddress(connectionInfo.getHostName(), CommonUtils.toInt(connectionInfo.getHostPort())).replaceIn(uri);
            }
        }
        return result;
    }

    /**
     * The PostgreSQL driver has no options for the user and password; it takes them only in the URI. As parameters they
     * replace the ones that the URI may already have.
     */
    @NotNull
    static String addCredentials(@NotNull String uri, @NotNull String user, @NotNull String password) {
        StringBuilder result = new StringBuilder(uri);
        char separator = uri.indexOf('?') < 0 ? '?' : '&';
        if (!user.isEmpty()) {
            result.append(separator).append("user=").append(encode(user));
            separator = '&';
        }
        if (!password.isEmpty()) {
            result.append(separator).append("password=").append(encode(password));
        }
        return result.toString();
    }

    /**
     * The BigQuery driver sends the dataset for table names without one with every query, and BigQuery refuses an empty one.
     * The dataset does not have to exist. With this one, the error for such a name says what is missing.
     */
    @NotNull
    static String addBigQueryDataset(@NotNull String uri) {
        if (BIGQUERY_DATASET.matcher(uri).find()) {
            return uri;
        }
        return uri + (uri.indexOf('?') < 0 ? "?" : uri.endsWith("?") || uri.endsWith("&") ? "" : "&") + "DatasetId=no_default_dataset";
    }

    /**
     * Next to a URI, the Snowflake driver ignores its options for the user and password, and the SQL Server one has none. In the URI, the ones given here replace
     * those that it may already have.
     */
    @NotNull
    static String addLogin(@NotNull Pattern pattern, @NotNull String uri, @NotNull String user, @NotNull String password) {
        Matcher parts = pattern.matcher(uri);
        if (user.isEmpty() && password.isEmpty() || !parts.matches()) {
            return uri;
        }
        String uriUser = user.isEmpty() ? CommonUtils.notEmpty(parts.group("user")) : encode(user);
        String uriPassword = password.isEmpty() ? parts.group("password") : encode(password);
        return parts.group("start") + uriUser + (uriPassword == null ? "" : ":" + uriPassword) + "@" + parts.group("rest");
    }

    /**
     * The password is an access token. The Databricks driver accepts no other options next to the URI, so the token goes
     * into it. Without a token, and without a login in the URI, the user signs in with the browser.
     *
     * @return the URI, or an empty string if the options have all of it
     */
    @NotNull
    static String addDatabricksLogin(@NotNull String uri, @NotNull String token, @NotNull Map<String, String> options) {
        if (DATABRICKS_LOGIN.matcher(uri).find()) {
            return uri;
        }
        char separator = uri.indexOf('?') < 0 ? '?' : '&';
        if (!token.isEmpty()) {
            return uri + separator + "accessToken=" + encode(token);
        }
        // With a URI, the driver leaves the sign-in to a library that completes only the first one of each process: later
        // connections would wait for it in vain. The driver's own sign-in has no such limit but needs separate options.
        Matcher parts = DATABRICKS_PARTS.matcher(uri);
        if (!parts.matches()) {
            return uri + separator + "authType=OauthU2M";
        }
        options.put("databricks.server_hostname", parts.group("host"));
        if (parts.group("port") != null) {
            options.put("databricks.port", parts.group("port"));
        }
        options.put("databricks.http_path", parts.group("path"));
        if (parts.group("query") != null) {
            for (String parameter : parts.group("query").split("&")) {
                int equals = parameter.indexOf('=');
                options.put(
                    "databricks." + parameter.substring(0, equals),
                    URLDecoder.decode(parameter.substring(equals + 1), StandardCharsets.UTF_8));
            }
        }
        options.put("databricks.auth_type", "external-browser");
        options.put("databricks.oauth.external_browser.timeout", "2m");
        return "";
    }

    @NotNull
    private static String encode(@NotNull String value) {
        return URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20");
    }

    @NotNull
    public AdbcConnection getAdbcConnection() throws DBCException {
        if (connection == null) {
            throw new DBCException("ADBC connection is closed");
        }
        return connection.getConnection();
    }

    boolean isResultBuffered() {
        return connection != null && connection.isResultBuffered();
    }

    boolean isCopyAllowed() {
        return connection != null && connection.isCopyAllowed();
    }

    /** True if a row limit goes at the end of the query. */
    boolean isLimitAppended() {
        return connection != null && (connection.isRedshift() || connection.isTrino() || connection.isSpark()
            || connection.isGizmoSQL() || connection.isBigQuery());
    }

    /** True for the databases where changing rows was tested. */
    boolean isEditable() {
        return connection != null && connection.isEditable();
    }

    @NotNull
    List<String> readPrimaryKey(@NotNull String catalog, @NotNull String schema, @NotNull String table) throws AdbcException {
        return connection.readPrimaryKey(catalog, schema, table);
    }

    @NotNull
    String getBinaryLiteral(@NotNull byte[] bytes, @NotNull String typeName) {
        String hex = HexFormat.of().formatHex(bytes);
        if (isSqlServer()) {
            return "GEOMETRY".equals(typeName) || "GEOGRAPHY".equals(typeName) ? getSqlServerGeometry(bytes, typeName) : "0x" + hex;
        }
        if (connection.isMariaDB() && "GEOMETRY".equals(typeName)) {
            return "ST_GeomFromWKB(x'" + hex + "')"; // it does not take bytes
        }
        if (isSQLite() || isMySQL()) {
            return "x'" + hex + "'";
        }
        // Without a type, as DuckDB also returns BIT and BIGNUM as bytes: it refuses this for them instead of storing another value
        return isResultBuffered() ? "'\\x" + hex + "'" : "'" + hex.replaceAll("..", "\\\\x$0") + "'";
    }

    /** The driver returns EWKB: WKB with a flag in the type if the reference system comes after it. SQL Server reads only WKB. */
    @NotNull
    private static String getSqlServerGeometry(@NotNull byte[] bytes, @NotNull String typeName) {
        byte[] wkb = bytes;
        int system = 0;
        if (bytes.length >= 9) {
            ByteBuffer source = ByteBuffer.wrap(bytes).order(bytes[0] == 0 ? ByteOrder.BIG_ENDIAN : ByteOrder.LITTLE_ENDIAN);
            int type = source.getInt(1);
            if ((type & EWKB_SYSTEM) != 0) {
                system = source.getInt(5);
                wkb = new byte[bytes.length - 4];
                ByteBuffer.wrap(wkb).order(source.order()).put(bytes[0]).putInt(type & ~EWKB_SYSTEM).put(bytes, 9, bytes.length - 9);
            }
        }
        return typeName.toLowerCase(Locale.ROOT) + "::STGeomFromWKB(0x" + HexFormat.of().formatHex(wkb) + ", " + system + ")";
    }

    boolean isMySQL() {
        return connection != null && connection.isMySQL();
    }

    boolean isSQLite() {
        return connection != null && connection.isSQLite();
    }

    boolean isSqlServer() {
        return connection != null && connection.isSqlServer();
    }

    boolean isTrino() {
        return connection != null && connection.isTrino();
    }

    boolean isClickHouse() {
        return connection != null && connection.isClickHouse();
    }

    @NotNull
    List<Field> describe(@NotNull String query, @NotNull List<Field> fields) {
        return connection.describe(query, fields);
    }

    @Nullable
    SqlServerQuery describeSqlServer(@NotNull String query) {
        return connection.describeSqlServer(query);
    }

    void cancelNative(@NotNull org.apache.arrow.adbc.core.AdbcStatement statement, @NotNull String queryId) throws AdbcException {
        if (isClickHouse()) {
            connection.killQuery(queryId);
        } else {
            statement.cancel();
        }
    }

    void limitRows(long limit) throws AdbcException {
        connection.limitRows(limit);
    }

    int readMoneyScale() throws AdbcException, IOException {
        return connection.readMoneyScale();
    }

    @NotNull
    org.apache.arrow.adbc.core.AdbcStatement createNativeStatement() throws DBCException, AdbcException {
        return createNativeStatement(AdbcNativeConnection.newId());
    }

    /** @param queryId for {@link #cancelNative} */
    @NotNull
    org.apache.arrow.adbc.core.AdbcStatement createNativeStatement(@NotNull String queryId) throws DBCException, AdbcException {
        if (connection == null) {
            throw new DBCException("ADBC connection is closed");
        }
        return connection.createStatement(queryId);
    }

    /**
     * Reads metadata. Like all native calls that start work on the connection, this runs one thread at a time. ADBC
     * leaves it to the client to serialize access to a connection, and DuckDB fails with "connection has an open result"
     * when two threads start work on it at once (for example, a query and the SQL editor's background metadata lookup).
     * <p>
     * The lock covers only the calls themselves, never the lifetime of a result set: DBeaver reads metadata while a
     * result set is still open. DuckDB then computes the rest of that result first. Waiting for the lock ends when the
     * monitor is cancelled.
     */
    <T> T callExclusively(@NotNull DBRProgressMonitor monitor, @NotNull ConnectionCall<T> call) throws Exception {
        lockConnection(monitor);
        try {
            saveUnfinishedResult();
            AdbcConnection adbc = getAdbcConnection();
            limitRows(0);
            T result = call.run(adbc);
            setStatements(null, null);
            return result;
        } finally {
            connectionLock.unlock();
        }
    }

    /**
     * Starts the query of a statement, one thread at a time.
     *
     * @param prepare passes the query to the driver. DuckDB computes the rest of an open result here, so until this
     *     returns, an interrupt stops the statement of that result and not this one.
     */
    <T> T executeExclusively(
        @NotNull AdbcStatement statement,
        @NotNull ConnectionCall<?> prepare,
        @NotNull ConnectionCall<T> execute
    ) throws Exception {
        lockConnection(statement.getSession().getProgressMonitor());
        try {
            saveUnfinishedResult();
            prepare.run(getAdbcConnection());
            setStatements(statement, null);
            // A cancel that came before the line above did not interrupt anything for this statement
            checkCancelled(statement);
            T result = execute.run(getAdbcConnection());
            setStatements(null, statement);
            return result;
        } finally {
            setStatements(null, unfinishedStatement);
            connectionLock.unlock();
        }
    }

    /**
     * Fetches rows of a statement, one thread at a time.
     *
     * @param fetch returns false if there are no more rows
     */
    boolean fetchExclusively(@NotNull AdbcStatement statement, @NotNull ConnectionCall<Boolean> fetch) throws Exception {
        lockConnection(statement.getSession().getProgressMonitor());
        try {
            setStatements(statement, unfinishedStatement);
            if (statement.isCancelled()) {
                throw new DBCException("Query cancelled");
            }
            boolean hasRows = false;
            try {
                hasRows = fetch.run(getAdbcConnection());
            } finally {
                if (!hasRows) { // no more rows, or failed or interrupted
                    finished(statement);
                }
            }
            if (!hasRows && statement.isCancelled()) {
                throw new DBCException("Query cancelled"); // the Redshift driver ends the result without an error
            }
            return hasRows;
        } finally {
            setStatements(null, unfinishedStatement);
            connectionLock.unlock();
        }
    }

    /**
     * The MySQL, MariaDB and Trino drivers send one result at a time and drop the rest of it, without an error, when
     * anything else runs on the connection. The PostgreSQL driver does the same or mixes the rows if the result comes through
     * COPY. The Redshift driver refuses the other work. An interrupt during this stops the unfinished statement.
     */
    private void saveUnfinishedResult() {
        AdbcStatement unfinished = unfinishedStatement;
        if (unfinished != null && connection != null && connection.isSingleResult()) {
            unfinished.saveResult();
        }
    }

    /**
     * Closes the result of a statement. DuckDB may compute all of an unread result before it closes it, so if the
     * statement is cancelled, this interrupts it first. The MySQL driver receives all remaining rows, so this always
     * interrupts it if there are any. The same goes for a PostgreSQL result that comes through COPY. The Redshift driver
     * receives them too and has no way to stop, so other work waits.
     */
    void closeResult(@NotNull AdbcStatement statement, @NotNull AdbcBatches result) {
        boolean locked = false;
        AdbcNativeConnection adbc = connection;
        boolean single = adbc != null && adbc.isSingleResult();
        try {
            if (statement.isCancelled() || single) {
                if (statement.isCancelled()) {
                    interrupt(statement);
                }
                // Another call may be computing the result; it goes on with its own work once that stops
                while (!locked && unfinishedStatement == statement) {
                    locked = connectionLock.tryLock(LOCK_POLL_MS, TimeUnit.MILLISECONDS);
                }
                boolean copy = locked && statement.isCopy() && unfinishedStatement == statement;
                if (locked && (single && adbc.isMySQL() || copy) && unfinishedStatement == statement
                    && !statement.isCancelled() && hasMoreRows(result)) {
                    interrupt(statement);
                }
                // The PostgreSQL driver leaves the rest of a COPY on the connection
                while (copy) {
                    copy = hasMoreRows(result);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        try {
            result.close();
            openResults.remove(result);
        } finally {
            finished(statement);
            if (locked) {
                connectionLock.unlock();
            }
        }
    }

    /** Has the result closed before the connection. Closing the connection frees the memory of its results. */
    void addResult(@NotNull AdbcBatches result) {
        openResults.add(result);
    }

    void closeNativeStatement(@NotNull org.apache.arrow.adbc.core.AdbcStatement statement) throws AdbcException {
        synchronized (releaseLock) {
            statement.close();
        }
    }

    private static boolean hasMoreRows(@NotNull AdbcBatches result) {
        try {
            return result.next();
        } catch (Exception e) {
            return false; // the result has ended
        }
    }

    private void lockConnection(@NotNull DBRProgressMonitor monitor) throws DBCException, InterruptedException {
        while (!connectionLock.tryLock(LOCK_POLL_MS, TimeUnit.MILLISECONDS)) {
            if (monitor.isCanceled()) {
                throw new DBCException("Cancelled while waiting for the ADBC connection");
            }
            checkOpen();
        }
        try {
            checkOpen();
        } catch (DBCException e) {
            connectionLock.unlock();
            throw e;
        }
    }

    private void checkOpen() throws DBCException {
        if (closing) {
            throw new DBCException("ADBC connection is closed");
        }
    }

    private static void checkCancelled(@NotNull AdbcStatement statement) throws DBCException {
        if (statement.isCancelled()) {
            throw new DBCException("Cancelled while waiting for the ADBC connection");
        }
    }

    private void setStatements(@Nullable AdbcStatement running, @Nullable AdbcStatement unfinished) {
        synchronized (statementLock) {
            runningStatement = running;
            if (unfinishedStatement != unfinished) {
                unfinishedStatement = unfinished;
                unfinishedInterrupted = false;
            }
        }
    }

    private void finished(@NotNull AdbcStatement statement) {
        synchronized (statementLock) {
            if (unfinishedStatement == statement) {
                unfinishedStatement = null;
                unfinishedInterrupted = false;
            }
        }
    }

    private void interrupt(@NotNull AdbcStatement statement) {
        try {
            cancelStatements(s -> s == statement);
        } catch (AdbcException e) {
            if (e.getStatus() != AdbcStatusCode.INVALID_STATE) { // nothing to cancel
                log.debug("Error cancelling ADBC statement", e); // not all drivers implement it
            }
        }
    }

    /**
     * Interrupts the native call in progress if it works for a matching statement. DuckDB interrupts whatever runs on
     * the connection, so cancelling a statement that is waiting or idle must not reach the driver while another one
     * runs. If no statement runs, a metadata read or the start of another query may be computing the unfinished result.
     * Interrupting that stops the result only; the other call goes on, and a second interrupt could stop it, so each
     * unfinished result gets one. DuckDB remembers an interrupt sent while the connection is idle. Holding
     * {@code statementLock} keeps the next statement from starting before the interrupt is sent.
     */
    void cancelStatements(@NotNull Predicate<AdbcStatement> filter) throws AdbcException {
        synchronized (statementLock) {
            if (runningStatement != null) {
                if (filter.test(runningStatement)) {
                    runningStatement.cancelNative();
                }
            } else if (unfinishedStatement != null && !unfinishedInterrupted && filter.test(unfinishedStatement)) {
                unfinishedInterrupted = true;
                unfinishedStatement.cancelNative();
            }
        }
    }

    /**
     * Cancels matching statements for the user.
     *
     * @throws DBCFeatureNotSupportedException if the driver does not implement cancel, as for SQLite, and the query
     *     still runs after a short wait. Without native cancel, a query stops only between batches of rows.
     */
    void cancel(@NotNull Predicate<AdbcStatement> filter) throws DBCException {
        try {
            try {
                cancelStatements(filter);
            } catch (AdbcException e) {
                // The MySQL driver says this if the query has ended, or is only about to start
                if (e.getStatus() != AdbcStatusCode.INVALID_STATE) {
                    throw e;
                }
                if (runsAfterWait(filter)) {
                    cancelStatements(filter);
                }
            }
        } catch (AdbcException e) {
            if (e.getStatus() != AdbcStatusCode.NOT_IMPLEMENTED) {
                throw new DBCException("Error cancelling ADBC statement", e);
            }
            if (runsAfterWait(filter)) {
                throw new DBCFeatureNotSupportedException(
                    "The ADBC driver of this connection cannot cancel a running query.\n\n"
                        + "The query goes on until it finishes. Other queries on this connection wait for it.");
            }
        }
    }

    private boolean runsAfterWait(@NotNull Predicate<AdbcStatement> filter) {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CANCEL_WAIT_MS);
        while (true) {
            synchronized (statementLock) {
                if (runningStatement == null || !filter.test(runningStatement)) {
                    return false;
                }
            }
            if (System.nanoTime() >= end) {
                return true;
            }
            try {
                Thread.sleep(LOCK_POLL_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }

    @Override
    public Object getDataSourceFeature(String featureId) {
        if (FEATURE_DATA_IMPORT.equals(featureId)) {
            return isEditable();
        }
        return super.getDataSourceFeature(featureId);
    }

    @NotNull
    @Override
    public DBPDataSourceInfo getInfo() {
        return info == null ? new AdbcDataSourceInfo("?", null, null, false) : info;
    }

    @NotNull
    @Override
    public SQLDialect getSQLDialect() {
        return dialect;
    }

    @NotNull
    @Override
    public DBCExecutionContext getDefaultContext(@NotNull DBRProgressMonitor monitor, boolean meta) {
        return this;
    }

    @NotNull
    @Override
    public DBCExecutionContext[] getAllContexts() {
        List<DBCExecutionContext> contexts = new ArrayList<>();
        contexts.add(this);
        contexts.addAll(isolatedContexts);
        return contexts.toArray(new DBCExecutionContext[0]);
    }

    @Override
    public long getContextId() {
        return id;
    }

    @NotNull
    @Override
    public String getContextName() {
        return "ADBC";
    }

    @NotNull
    @Override
    public DBSInstance getOwnerInstance() {
        return this;
    }

    @Override
    public boolean isConnected() {
        return connection != null && !closing;
    }

    @NotNull
    @Override
    public DBCSession openSession(@NotNull DBRProgressMonitor monitor, @NotNull DBCExecutionPurpose purpose, @NotNull String task) {
        return new AdbcSession(monitor, purpose, task, this, this);
    }

    @Override
    public void checkContextAlive(DBRProgressMonitor monitor) {
    }

    @NotNull
    @Override
    public DBCExecutionContext openIsolatedContext(
        @NotNull DBRProgressMonitor monitor,
        @NotNull String purpose,
        @Nullable DBCExecutionContext initFrom
    ) {
        AdbcIsolatedContext context = new AdbcIsolatedContext(this, purpose);
        isolatedContexts.add(context);
        return context;
    }

    boolean hasIsolatedContext(@NotNull AdbcIsolatedContext context) {
        return isolatedContexts.contains(context);
    }

    boolean removeIsolatedContext(@NotNull AdbcIsolatedContext context) {
        return isolatedContexts.remove(context);
    }

    @Override
    public void invalidateContext(@NotNull DBRProgressMonitor monitor, @NotNull DBCInvalidatePhase phase) {
    }

    @Nullable
    @Override
    public DBCExecutionContextDefaults getContextDefaults() {
        return null;
    }

    @Override
    public void close() {
        isolatedContexts.forEach(AdbcIsolatedContext::close);
        if (connection != null && !closing) {
            closing = true;
            if (!closeConnection(CLOSE_WAIT_MS)) {
                // For example, a query of a driver that cannot cancel. Closing the connection now would crash DBeaver
                Thread thread = new Thread(() -> closeConnection(Long.MAX_VALUE), "Close ADBC connection");
                thread.setDaemon(true);
                thread.start();
            }
        }
        catalogs = null;
        QMUtils.getDefaultHandler().handleContextClose(this);
    }

    /**
     * Stops the running query and closes the connection after the native call in progress, as other threads may still use
     * the connection and its results.
     *
     * @return false if the call did not end in time
     */
    private boolean closeConnection(long waitMs) {
        long start = System.nanoTime();
        long lastCancel = 0;
        boolean locked = false;
        boolean interrupted = false;
        while (!locked) {
            long now = System.nanoTime();
            if (lastCancel == 0 || now - lastCancel >= TimeUnit.MILLISECONDS.toNanos(CANCEL_WAIT_MS)) {
                lastCancel = now; // again, as a query that was only about to start does not stop
                try {
                    cancelStatements(statement -> true);
                } catch (AdbcException | RuntimeException e) {
                    log.debug("Cannot cancel before closing the ADBC connection", e);
                }
            }
            if (TimeUnit.NANOSECONDS.toMillis(now - start) >= waitMs) {
                break;
            }
            try {
                locked = connectionLock.tryLock(LOCK_POLL_MS, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                interrupted = true;
                break;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
        if (!locked) {
            return false;
        }
        try {
            setStatements(null, null); // no cancel from now on
            openResults.forEach(AdbcBatches::close);
            openResults.clear();
            synchronized (releaseLock) {
                connection.close();
            }
        } catch (Exception e) {
            log.debug("Error closing ADBC connection", e);
        } finally {
            connection = null;
            connectionLock.unlock();
        }
        return true;
    }

    @NotNull
    @Override
    public DBSInstance getDefaultInstance() {
        return this;
    }

    @NotNull
    @Override
    public Collection<? extends DBSInstance> getAvailableInstances() {
        return Collections.singletonList(this);
    }

    @Override
    public void shutdown(@NotNull DBRProgressMonitor monitor) {
        close();
    }

    @NotNull
    @Override
    public DBPExclusiveResource getExclusiveLock() {
        return exclusiveLock;
    }

    @NotNull
    private static AdbcObjects.CatalogInfo withoutEmptySchemas(@NotNull AdbcObjects.CatalogInfo catalog) {
        return new AdbcObjects.CatalogInfo(catalog.name(), catalog.schemas().stream()
            .filter(schema -> !SQL_SERVER_SCHEMAS.contains(schema.name()) || schema.tables() != null && !schema.tables().isEmpty()).toList());
    }

    @Association
    public List<AdbcCatalog> getCatalogs(@NotNull DBRProgressMonitor monitor) throws DBException {
        List<AdbcCatalog> cached = catalogs;
        if (cached != null) {
            return cached;
        }
        try {
            return callExclusively(monitor, adbc -> {
                // Another thread may have read them while this one waited
                List<AdbcCatalog> result = catalogs;
                if (result == null) {
                    result = new ArrayList<>();
                    // The Databricks and Spark drivers run queries for each schema to list tables, so a schema reads its own when opened
                    boolean lazy = dialect instanceof AdbcDatabricksDialect;
                    List<AdbcObjects.CatalogInfo> infos = isClickHouse() ? connection.readClickHouseTables()
                        : lazy ? AdbcObjects.readSchemas(adbc) : AdbcObjects.readTables(adbc);
                    for (AdbcObjects.CatalogInfo catalogInfo : infos) {
                        result.add(new AdbcCatalog(this, isSqlServer() ? withoutEmptySchemas(catalogInfo) : catalogInfo));
                    }
                    catalogs = result;
                }
                return result;
            });
        } catch (DBException e) {
            throw e;
        } catch (Exception e) {
            throw new DBCException("Error reading ADBC objects", e);
        }
    }

    @Override
    public Collection<? extends DBSObject> getChildren(@NotNull DBRProgressMonitor monitor) throws DBException {
        return getCatalogs(monitor);
    }

    @Override
    public DBSObject getChild(@NotNull DBRProgressMonitor monitor, @NotNull String childName) throws DBException {
        return AdbcCatalog.findByName(getCatalogs(monitor), childName);
    }

    @NotNull
    @Override
    public Class<? extends DBSObject> getPrimaryChildType(@Nullable DBRProgressMonitor monitor) {
        return AdbcCatalog.class;
    }

    @Override
    public void cacheStructure(@NotNull DBRProgressMonitor monitor, int scope) throws DBException {
        getCatalogs(monitor);
    }

    @Override
    public <T> T getAdapter(@NotNull Class<T> adapter) {
        if (adapter == DBSObjectContainer.class) {
            return adapter.cast(this);
        }
        return super.getAdapter(adapter);
    }
}
