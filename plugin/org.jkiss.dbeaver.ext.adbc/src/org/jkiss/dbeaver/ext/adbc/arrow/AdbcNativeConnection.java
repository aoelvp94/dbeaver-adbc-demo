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
import org.apache.arrow.adbc.core.AdbcStatement;
import org.apache.arrow.adbc.core.TypedKey;
import org.apache.arrow.adbc.driver.jni.JniDriver;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.ipc.ArrowReader;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

/**
 * Owns the allocator, database and connection handles of one native ADBC driver instance.
 */
public final class AdbcNativeConnection implements AutoCloseable {

    public static final String OPTION_DRIVER = "jni.driver";
    public static final String OPTION_ENTRYPOINT = "entrypoint";

    /**
     * Statement option of the PostgreSQL driver. By default it streams results with COPY, but PostgreSQL allows one COPY
     * at a time per connection: a second query breaks the first result, or its rows end up in it without an error.
     * COPY also rejects SHOW and EXPLAIN. Without it, the driver reads the whole result into memory first.
     */
    private static final TypedKey<String> POSTGRESQL_USE_COPY = new TypedKey<>("adbc.postgresql.use_copy", String.class);

    private final BufferAllocator allocator;
    private final AdbcDatabase database;
    private final AdbcConnection connection;
    private final boolean postgresql;

    private AdbcNativeConnection(BufferAllocator allocator, AdbcDatabase database, AdbcConnection connection) {
        this.allocator = allocator;
        this.database = database;
        this.connection = connection;
        this.postgresql = supportsUseCopy(connection);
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
            return new AdbcNativeConnection(allocator, database, database.connect());
        } catch (AdbcException | RuntimeException e) {
            closeQuietly(database);
            allocator.close();
            throw e;
        }
    }

    public BufferAllocator getAllocator() {
        return allocator;
    }

    public AdbcConnection getConnection() {
        return connection;
    }

    /**
     * True if the driver reads whole results into memory, so that a row limit has to be part of the query.
     */
    public boolean isResultBuffered() {
        return postgresql;
    }

    /**
     * Creates a statement whose result stays valid while other statements run on the connection.
     */
    public AdbcStatement createStatement() throws AdbcException {
        AdbcStatement statement = connection.createStatement();
        if (postgresql) {
            try {
                statement.setOption(POSTGRESQL_USE_COPY, "false");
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

    /** Only the PostgreSQL driver knows the option; the others reject it. */
    private static boolean supportsUseCopy(AdbcConnection connection) {
        AdbcStatement statement = null;
        try {
            statement = connection.createStatement();
            statement.setOption(POSTGRESQL_USE_COPY, "false");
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
