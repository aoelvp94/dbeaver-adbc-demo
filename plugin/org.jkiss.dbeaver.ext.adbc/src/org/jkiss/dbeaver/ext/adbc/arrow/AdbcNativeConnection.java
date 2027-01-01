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
package org.jkiss.dbeaver.ext.adbc.arrow;

import org.apache.arrow.adbc.core.AdbcConnection;
import org.apache.arrow.adbc.core.AdbcDatabase;
import org.apache.arrow.adbc.core.AdbcException;
import org.apache.arrow.adbc.core.AdbcInfoCode;
import org.apache.arrow.adbc.core.AdbcStatement;
import org.apache.arrow.adbc.core.TypedKey;
import org.apache.arrow.adbc.driver.jni.JniDriver;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.apache.arrow.vector.types.pojo.Field;

import java.io.IOException;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Owns the allocator, database and connection handles of one native ADBC driver instance.
 */
public final class AdbcNativeConnection implements AutoCloseable {

    public static final String OPTION_DRIVER = "jni.driver";
    public static final String OPTION_ENTRYPOINT = "entrypoint";

    /**
     * Statement option of the PostgreSQL driver. By default it streams results with COPY, but PostgreSQL allows one COPY
     * at a time per connection: a second query breaks the first result, or its rows end up in it without an error.
     * COPY also rejects SHOW and EXPLAIN. Without it, the driver reads the whole result into memory first. Statements
     * use COPY only after {@link #useCopy}.
     */
    private static final TypedKey<String> POSTGRESQL_USE_COPY = new TypedKey<>("adbc.postgresql.use_copy", String.class);

    /**
     * Statement option of the MySQL driver. Without it, a date such as 0000-00-00 makes the whole query fail. It returns
     * them as NULL, like DBeaver's JDBC connections to MySQL.
     */
    private static final TypedKey<String> MYSQL_ZERO_DATES =
        new TypedKey<>("mysql.query.zero_datetime_behavior", String.class);
    private static final TypedKey<String> MARIADB_ZERO_DATES =
        new TypedKey<>("mariadb.query.zero_datetime_behavior", String.class);

    /**
     * Statement options of the ClickHouse driver. It uses one session per connection, and ClickHouse refuses a query
     * while another one runs in the same session, so each statement gets its own.
     */
    private static final TypedKey<String> CLICKHOUSE_SESSION = new TypedKey<>("clickhouse.client.session_id", String.class);
    private static final TypedKey<String> CLICKHOUSE_QUERY = new TypedKey<>("clickhouse.client.query_id", String.class);
    // JSON and other types without an Arrow type as text. Older servers do not know the setting
    private static final TypedKey<String> CLICKHOUSE_OTHER_TYPES =
        new TypedKey<>("clickhouse.setting.output_format_arrow_unsupported_types", String.class);
    // The server compresses results with one thread, which takes longer than sending them within the same computer
    private static final String HTTP_COMPRESSION = "enable_http_compression";
    private static final TypedKey<String> CLICKHOUSE_COMPRESSION =
        new TypedKey<>("clickhouse.setting." + HTTP_COMPRESSION, String.class);
    private static final Pattern LOCAL_URI =
        Pattern.compile("[a-z]+://([^/?#]*@)?(localhost|127\\.0\\.0\\.1|\\[::1])(:\\d+)?([/?#].*)?", Pattern.CASE_INSENSITIVE);

    // The driver collects this much of a COPY before it returns the first rows. The default of 16 MB takes long on a network
    private static final TypedKey<String> POSTGRESQL_BATCH_BYTES =
        new TypedKey<>("adbc.postgresql.batch_size_hint_bytes", String.class);
    private static final TypedKey<String> POSTGRESQL_TRANSACTION_STATUS =
        new TypedKey<>("adbc.postgresql.transaction_status", String.class);

    // Without it, the driver returns a DATETIMEOFFSET in UTC
    private static final TypedKey<String> SQL_SERVER_OFFSETS = new TypedKey<>("mssql.query.datetimeoffset_type", String.class);

    private final BufferAllocator allocator;
    private final AdbcDatabase database;
    private final AdbcConnection connection;
    private final boolean postgresql;
    // False for other databases that the PostgreSQL driver connects to. They may not support COPY to the client
    private boolean copySupported;
    // The option of the MySQL or MariaDB driver, or null for other drivers
    private final TypedKey<String> zeroDates;
    private final boolean clickHouse;
    private boolean clickHouseText;
    private boolean compressed = true;
    private ZoneId clickHouseZone = ZoneOffset.UTC;
    private String productName;
    private String productVersion;
    private long rowLimit;

    private AdbcNativeConnection(BufferAllocator allocator, AdbcDatabase database, AdbcConnection connection) {
        this.allocator = allocator;
        this.database = database;
        this.connection = connection;
        this.postgresql = supportsOption(connection, POSTGRESQL_USE_COPY, "false");
        this.zeroDates = postgresql ? null
            : supportsOption(connection, MYSQL_ZERO_DATES, "convert_to_null") ? MYSQL_ZERO_DATES
            : supportsOption(connection, MARIADB_ZERO_DATES, "convert_to_null") ? MARIADB_ZERO_DATES : null;
        this.clickHouse = !postgresql && zeroDates == null && supportsOption(connection, CLICKHOUSE_SESSION, newId());
    }

    /**
     * @param driver path to a native driver library, or a driver manifest name resolvable by the ADBC driver manager
     * @param entrypoint driver init symbol, or null for the default {@code AdbcDriverInit}
     * @param options database options passed to {@code AdbcDatabaseSetOption}
     */
    public static AdbcNativeConnection open(String driver, String entrypoint, Map<String, String> options) throws AdbcException {
        BufferAllocator allocator = new RootAllocator();
        AdbcDatabase database = null;
        try {
            Map<String, Object> params = new HashMap<>(options);
            params.put(OPTION_DRIVER, driver);
            if (entrypoint != null && !entrypoint.isEmpty()) {
                params.put(OPTION_ENTRYPOINT, entrypoint);
            }
            database = new JniDriver(allocator).open(params);
            AdbcNativeConnection result = new AdbcNativeConnection(allocator, database, database.connect());
            try {
                if (result.clickHouse) {
                    result.compressed = isCompressed(options);
                    result.readClickHouseInfo();
                } else {
                    result.readInfo();
                    if (result.isSpark()) {
                        result.ping();
                    }
                    result.copySupported = result.postgresql && result.isPostgreSQLServer();
                }
            } catch (AdbcException | RuntimeException e) {
                closeQuietly(result.connection);
                throw e;
            }
            return result;
        } catch (AdbcException | RuntimeException e) {
            closeQuietly(database);
            allocator.close();
            throw e;
        }
    }

    /** False if the ClickHouse server is on this computer, unless the connection says something about compression. */
    static boolean isCompressed(Map<String, String> options) {
        String uri = options.getOrDefault("uri", "");
        return uri.contains(HTTP_COMPRESSION) || options.containsKey(CLICKHOUSE_COMPRESSION.getKey())
            || !LOCAL_URI.matcher(uri).matches();
    }

    public BufferAllocator getAllocator() {
        return allocator;
    }

    public AdbcConnection getConnection() {
        return connection;
    }

    /**
     * True if the driver reads whole results into memory unless it uses COPY, so that a row limit has to be part of the query.
     */
    public boolean isResultBuffered() {
        return postgresql;
    }

    /**
     * True for the MySQL and MariaDB drivers. They stream one result at a time: other work on the connection ends an open result early,
     * without an error.
     */
    public boolean isMySQL() {
        return zeroDates != null;
    }

    public boolean isMariaDB() {
        return zeroDates == MARIADB_ZERO_DATES;
    }

    public boolean isClickHouse() {
        return clickHouse;
    }

    /** True for the Trino driver. Other work on the connection ends an open result early, without an error. */
    public boolean isTrino() {
        return "Trino".equals(productName);
    }

    /** True for the Redshift driver. It refuses other work on the connection while a result is open. */
    public boolean isRedshift() {
        return "Amazon Redshift".equals(productName);
    }

    /** True for GizmoSQL, through the Flight SQL driver. Other work in the session ends an open result with an error. */
    public boolean isGizmoSQL() {
        return "gizmosql".equals(productName);
    }

    public boolean isBigQuery() {
        return "BigQuery".equals(productName);
    }

    public boolean isSnowflake() {
        return "Snowflake".equals(productName);
    }

    public boolean isDuckDB() {
        return "duckdb".equalsIgnoreCase(productName);
    }

    public boolean isSQLite() {
        return "SQLite".equalsIgnoreCase(productName);
    }

    /** True for the databases where changing rows was tested. */
    public boolean isEditable() {
        return copySupported || isMySQL() || isSqlServer() || isDuckDB() || isSQLite();
    }

    /** The columns of the primary key of a table, or none, in one of the databases of {@link #isEditable}. */
    public List<String> readPrimaryKey(String catalog, String schema, String table) throws AdbcException {
        String query;
        if (postgresql) {
            query = "SELECT a.attname::text FROM pg_catalog.pg_index i JOIN pg_catalog.pg_class c ON c.oid = i.indrelid"
                + " JOIN pg_catalog.pg_namespace n ON n.oid = c.relnamespace"
                + " JOIN pg_catalog.pg_attribute a ON a.attrelid = c.oid AND a.attnum = ANY (i.indkey)"
                + " WHERE i.indisprimary AND n.nspname = " + quote(schema) + " AND c.relname = " + quote(table) + " ORDER BY a.attnum";
        } else if (isMySQL()) {
            query = "SELECT column_name FROM information_schema.key_column_usage WHERE constraint_name = 'PRIMARY' AND table_schema = "
                + quote(catalog) + " AND table_name = " + quote(table) + " ORDER BY ordinal_position";
        } else if (isSqlServer()) {
            String database = "[" + catalog.replace("]", "]]") + "]";
            query = "SELECT c.name FROM " + database + ".sys.indexes i"
                + " JOIN " + database + ".sys.objects o ON o.object_id = i.object_id"
                + " JOIN " + database + ".sys.schemas s ON s.schema_id = o.schema_id"
                + " JOIN " + database + ".sys.index_columns k ON k.object_id = i.object_id AND k.index_id = i.index_id"
                + " JOIN " + database + ".sys.columns c ON c.object_id = i.object_id AND c.column_id = k.column_id"
                + " WHERE i.is_primary_key = 1 AND s.name = N" + quote(schema) + " AND o.name = N" + quote(table) + " ORDER BY k.key_ordinal";
        } else if (isDuckDB()) {
            query = "SELECT unnest(constraint_column_names) FROM duckdb_constraints() WHERE constraint_type = 'PRIMARY KEY' AND database_name = "
                + quote(catalog) + " AND schema_name = " + quote(schema) + " AND table_name = " + quote(table);
        } else {
            query = "SELECT name FROM pragma_table_info(" + quote(table) + (catalog.isEmpty() ? "" : ", " + quote(catalog))
                + ") WHERE pk > 0 ORDER BY pk";
        }
        return readText(query).stream().map(row -> row.get(0)).toList();
    }

    private String quote(String value) {
        return "'" + (isMySQL() ? value.replace("\\", "\\\\") : value).replace("'", "''") + "'";
    }

    /** True for the SQL Server driver. It waits forever if other work starts on the connection while a result is open. */
    public boolean isSqlServer() {
        return "Microsoft SQL Server".equals(productName);
    }

    public boolean isSpark() {
        return "Apache Spark".equals(productName);
    }

    /** True for the Spark driver with the Thrift protocol of HiveServer2. */
    public boolean isSparkThrift() {
        return isSpark() && productVersion != null && productVersion.contains("HiveServer2");
    }

    /** True if an open result has to be read into memory before other work starts on the connection. */
    public boolean isSingleResult() {
        return postgresql || isMySQL() || isRedshift() || isTrino() || isGizmoSQL() || isSqlServer();
    }

    /** The name of the database product, or null if the driver does not know it. */
    public String getProductName() {
        return productName;
    }

    /** The version of the database product, or null if the driver does not know it. */
    public String getProductVersion() {
        return productVersion;
    }

    /**
     * Limits the rows of the queries that follow, on MySQL, MariaDB, Snowflake and SQL Server only. Closing a result of the first two reads
     * all of its rows, and a query with two columns of the same name does not work as a subquery. Snowflake computes the whole
     * result before it returns the first row. A LIMIT in the query has priority on MySQL and MariaDB. On SQL Server the
     * limit also applies to the rows that a statement changes, so it is only for queries.
     *
     * @param limit 0 for no limit
     */
    public void limitRows(long limit) throws AdbcException {
        if (!isMySQL() && !isSnowflake() && !isSqlServer() || limit == rowLimit) {
            return;
        }
        try (AdbcStatement statement = connection.createStatement()) {
            statement.setSqlQuery(isMySQL() ? "SET sql_select_limit = " + (limit > 0 ? limit : "DEFAULT")
                : isSqlServer() ? "SET ROWCOUNT " + Math.min(limit, Integer.MAX_VALUE)
                : limit > 0 ? "ALTER SESSION SET ROWS_PER_RESULTSET = " + limit : "ALTER SESSION UNSET ROWS_PER_RESULTSET");
            statement.executeUpdate();
            rowLimit = limit;
        } catch (AdbcException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** The Spark driver connects with the first query, so without one a wrong address or login would show only later. */
    private void ping() throws AdbcException {
        try (AdbcStatement statement = connection.createStatement()) {
            statement.setSqlQuery("SELECT 1");
            statement.executeQuery().close();
        } catch (AdbcException e) {
            throw e;
        } catch (Exception e) {
            throw AdbcException.io(e.getMessage()).withCause(e);
        }
    }

    private boolean isPostgreSQLServer() {
        try (AdbcStatement statement = createStatement()) {
            statement.setSqlQuery("SELECT version() LIKE 'PostgreSQL %' AND version() NOT LIKE '%Redshift%'");
            try (AdbcStatement.QueryResult result = statement.executeQuery()) {
                ArrowReader reader = result.getReader();
                return reader.loadNextBatch() && Boolean.TRUE.equals(reader.getVectorSchemaRoot().getVector(0).getObject(0));
            }
        } catch (Exception e) {
            return false;
        }
    }

    private void readInfo() {
        try (ArrowReader reader = connection.getInfo(new AdbcInfoCode[]{AdbcInfoCode.VENDOR_NAME, AdbcInfoCode.VENDOR_VERSION})) {
            while (reader.loadNextBatch()) {
                VectorSchemaRoot root = reader.getVectorSchemaRoot();
                for (int row = 0; row < root.getRowCount(); row++) {
                    Object value = root.getVector(1).getObject(row);
                    if (value == null) {
                        continue;
                    }
                    int code = ((Number) root.getVector(0).getObject(row)).intValue();
                    if (code == AdbcInfoCode.VENDOR_NAME.getValue()) {
                        productName = value.toString();
                    } else if (code == AdbcInfoCode.VENDOR_VERSION.getValue()) {
                        productVersion = value.toString();
                    }
                }
            }
        } catch (AdbcException | IOException | RuntimeException ignored) {
            // Only shown to the user; not all drivers have it
        }
    }

    /**
     * Creates a statement whose result stays valid while other statements run on the connection.
     */
    public AdbcStatement createStatement() throws AdbcException {
        return createStatement(newId());
    }

    /**
     * As {@link #createStatement()}.
     *
     * @param queryId for {@link #killQuery}; only ClickHouse uses it
     */
    public AdbcStatement createStatement(String queryId) throws AdbcException {
        AdbcStatement statement = connection.createStatement();
        if (postgresql || isMySQL() || clickHouse || isSqlServer()) {
            try {
                if (postgresql) {
                    statement.setOption(POSTGRESQL_USE_COPY, "false");
                } else if (clickHouse) {
                    statement.setOption(CLICKHOUSE_SESSION, newId());
                    statement.setOption(CLICKHOUSE_QUERY, queryId);
                    if (!compressed) {
                        statement.setOption(CLICKHOUSE_COMPRESSION, "0");
                    }
                    if (clickHouseText) {
                        statement.setOption(CLICKHOUSE_OTHER_TYPES, "text");
                    }
                } else if (isSqlServer()) {
                    statement.setOption(SQL_SERVER_OFFSETS, "timestamp_with_offset");
                } else {
                    statement.setOption(zeroDates, "convert_to_null");
                }
            } catch (AdbcException | RuntimeException e) {
                closeQuietly(statement);
                throw e;
            }
        }
        return statement;
    }

    /**
     * The number of decimals in PostgreSQL money values. It depends on the server's {@code lc_monetary} setting, which a
     * session can change.
     */
    public int readMoneyScale() throws AdbcException, IOException {
        try (AdbcStatement statement = createStatement()) {
            statement.setSqlQuery("SELECT 1::money");
            try (AdbcStatement.QueryResult result = statement.executeQuery()) {
                ArrowReader reader = result.getReader();
                if (!reader.loadNextBatch() || !(reader.getVectorSchemaRoot().getVector(0) instanceof BigIntVector one)) {
                    throw new IOException("Cannot read the number of decimals of the money type");
                }
                return Long.toString(one.get(0)).length() - 1;
            }
        } catch (AdbcException | IOException | RuntimeException e) {
            throw e;
        } catch (Exception e) {
            throw new IOException(e);
        }
    }

    /**
     * True if a query can stream its result with COPY. Not in an open transaction: closing such a result early cancels the
     * query, which would make the transaction fail.
     */
    public boolean isCopyAllowed() {
        try {
            return copySupported && "idle".equals(connection.getOption(POSTGRESQL_TRANSACTION_STATUS));
        } catch (AdbcException | RuntimeException e) {
            return false;
        }
    }

    /**
     * Makes a PostgreSQL statement stream its result with COPY. The result must be read to its end or saved before other
     * work starts on the connection.
     */
    public static void useCopy(AdbcStatement statement) throws AdbcException {
        statement.setOption(POSTGRESQL_USE_COPY, "true");
        statement.setOption(POSTGRESQL_BATCH_BYTES, "1048576");
    }

    public static String newId() {
        return UUID.randomUUID().toString();
    }

    /** The ClickHouse driver connects with the first query, and does not tell the version. */
    private void readClickHouseInfo() throws AdbcException {
        List<String> row = readText(
            "SELECT version(), timezone(), toString(count()) FROM system.settings WHERE name = 'output_format_arrow_unsupported_types'").get(0);
        productName = "ClickHouse";
        productVersion = row.get(0);
        clickHouseZone = ZoneId.of(row.get(1));
        clickHouseText = !"0".equals(row.get(2));
    }

    /** Reads a result that has only text columns. */
    private List<List<String>> readText(String query) throws AdbcException {
        try (AdbcStatement statement = createStatement()) {
            statement.setSqlQuery(query);
            List<List<String>> rows = new ArrayList<>();
            try (AdbcStatement.QueryResult result = statement.executeQuery()) {
                ArrowReader reader = result.getReader();
                while (reader.loadNextBatch()) {
                    VectorSchemaRoot root = reader.getVectorSchemaRoot();
                    for (int row = 0; row < root.getRowCount(); row++) {
                        List<String> values = new ArrayList<>();
                        for (FieldVector vector : root.getFieldVectors()) {
                            values.add(String.valueOf(vector.getObject(row)));
                        }
                        rows.add(values);
                    }
                }
            }
            return rows;
        } catch (AdbcException e) {
            throw e;
        } catch (Exception e) {
            throw AdbcException.io(e.getMessage()).withCause(e);
        }
    }

    /** The ClickHouse driver does not list objects. A database is a catalog without schemas, as for MySQL. */
    public List<AdbcObjects.CatalogInfo> readClickHouseTables() throws AdbcException {
        Map<String, List<AdbcObjects.TableInfo>> tables = new LinkedHashMap<>();
        for (List<String> row : readText("SELECT name FROM system.databases WHERE name != 'INFORMATION_SCHEMA' ORDER BY name")) {
            tables.put(row.get(0), new ArrayList<>());
        }
        for (List<String> row : readText(
            "SELECT database, name, if(engine LIKE '%View', 'VIEW', 'TABLE') FROM system.tables WHERE NOT is_temporary ORDER BY database, name")) {
            List<AdbcObjects.TableInfo> database = tables.get(row.get(0));
            if (database != null) {
                database.add(new AdbcObjects.TableInfo(row.get(1), row.get(2)));
            }
        }
        List<AdbcObjects.CatalogInfo> result = new ArrayList<>();
        tables.forEach((name, list) -> result.add(new AdbcObjects.CatalogInfo(name, List.of(new AdbcObjects.SchemaInfo("", list)))));
        return result;
    }

    /**
     * Adds the ClickHouse types to the columns of a query. Arrow has only the numbers of a DateTime, an IPv4 or an Enum.
     * Returns the columns unchanged for other drivers, or if ClickHouse cannot describe the query.
     */
    public List<Field> describe(String query, List<Field> fields) {
        if (!clickHouse || fields.stream().noneMatch(ClickHouseTypes::isAmbiguous)) {
            return fields;
        }
        try {
            // The line break ends a trailing comment
            List<List<String>> columns = readText("DESCRIBE TABLE (" + query + "\n)");
            return ClickHouseTypes.addTypes(fields, columns, clickHouseZone);
        } catch (AdbcException e) {
            return fields;
        }
    }

    /** How to read all rows of a SQL Server query in less time, or null to run the query as it is. */
    public SqlServerQuery describeSqlServer(String query) {
        if (!isSqlServer() || !SqlServerQuery.isSupported(query)) {
            return null;
        }
        try {
            return SqlServerQuery.of(query, readText(SqlServerQuery.DESCRIBE.formatted(SqlServerQuery.literal(query))));
        } catch (AdbcException e) {
            return null; // the query itself will show the error
        }
    }

    /** The ClickHouse driver cannot cancel, so this asks the server to stop the query. */
    public void killQuery(String queryId) throws AdbcException {
        try (AdbcConnection other = database.connect(); AdbcStatement statement = other.createStatement()) {
            statement.setSqlQuery("KILL QUERY WHERE query_id = '" + queryId + "' ASYNC");
            statement.executeUpdate();
        } catch (AdbcException e) {
            throw e;
        } catch (Exception e) {
            throw AdbcException.io(e.getMessage()).withCause(e);
        }
    }

    /** Tells drivers apart: they reject the options of the others. */
    private static boolean supportsOption(AdbcConnection connection, TypedKey<String> option, String value) {
        AdbcStatement statement = null;
        try {
            statement = connection.createStatement();
            statement.setOption(option, value);
            return true;
        } catch (AdbcException | RuntimeException e) {
            return false;
        } finally {
            closeQuietly(statement);
        }
    }

    @Override
    public void close() throws Exception {
        try {
            connection.close();
        } finally {
            try {
                database.close();
            } finally {
                allocator.close();
            }
        }
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable != null) {
            try {
                closeable.close();
            } catch (Exception ignored) {
            }
        }
    }
}
