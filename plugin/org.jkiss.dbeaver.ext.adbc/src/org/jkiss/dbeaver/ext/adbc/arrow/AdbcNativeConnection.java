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
import org.apache.arrow.adbc.driver.jni.JniDriver;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;

import java.util.HashMap;
import java.util.Map;

/**
 * Owns the allocator, database and connection handles of one native ADBC driver instance.
 */
public final class AdbcNativeConnection implements AutoCloseable {

    public static final String OPTION_DRIVER = "jni.driver";
    public static final String OPTION_ENTRYPOINT = "entrypoint";

    private final BufferAllocator allocator;
    private final AdbcDatabase database;
    private final AdbcConnection connection;

    private AdbcNativeConnection(BufferAllocator allocator, AdbcDatabase database, AdbcConnection connection) {
        this.allocator = allocator;
        this.database = database;
        this.connection = connection;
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
