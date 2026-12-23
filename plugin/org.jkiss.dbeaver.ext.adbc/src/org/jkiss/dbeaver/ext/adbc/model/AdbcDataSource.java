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
import org.jkiss.code.NotNull;
import org.jkiss.code.Nullable;
import org.jkiss.dbeaver.DBException;
import org.jkiss.dbeaver.Log;
import org.jkiss.dbeaver.ext.adbc.AdbcConstants;
import org.jkiss.dbeaver.ext.adbc.arrow.AdbcNativeConnection;
import org.jkiss.dbeaver.ext.adbc.arrow.AdbcObjects;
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
import org.jkiss.dbeaver.model.qm.QMUtils;
import org.jkiss.dbeaver.model.runtime.DBRProgressMonitor;
import org.jkiss.dbeaver.model.sql.SQLDialect;
import org.jkiss.dbeaver.model.struct.DBSInstance;
import org.jkiss.dbeaver.model.struct.DBSObject;
import org.jkiss.dbeaver.model.struct.DBSObjectContainer;
import org.jkiss.utils.CommonUtils;

import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Predicate;

/**
 * Data source backed by a native ADBC driver loaded through the Arrow ADBC JNI driver manager.
 * It is its own default execution context. All contexts, including isolated ones, share a single ADBC connection.
 */
public class AdbcDataSource extends AbstractDataSource implements DBSInstance, DBCExecutionContext, DBSObjectContainer {

    private static final Log log = Log.getLog(AdbcDataSource.class);
    private static final long LOCK_POLL_MS = 100;

    /**
     * Native calls on the shared ADBC connection.
     */
    @FunctionalInterface
    interface ConnectionCall<T> {
        T run(@NotNull AdbcConnection connection) throws Exception;
    }

    private final SQLDialect dialect = new AdbcDialect();
    private final long id = AbstractExecutionContext.generateContextId();
    private final DBPExclusiveResource exclusiveLock = new SimpleExclusiveLock();
    // Fair, so that a long fetch, which takes it once per batch, does not starve other threads
    private final ReentrantLock connectionLock = new ReentrantLock(true);
    private final Object runningLock = new Object();
    private AdbcStatement runningStatement;
    private final List<AdbcIsolatedContext> isolatedContexts = new CopyOnWriteArrayList<>();
    private AdbcNativeConnection connection;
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
            if (!key.startsWith(AdbcConstants.PARAM_PREFIX)) {
                options.put(key, value);
            }
        });
        if (!CommonUtils.isEmpty(connectionInfo.getDatabaseName())) {
            options.put(databaseOption, connectionInfo.getDatabaseName());
        }
        if (!CommonUtils.isEmpty(connectionInfo.getUserName())) {
            options.put("username", connectionInfo.getUserName());
        }
        if (!CommonUtils.isEmpty(connectionInfo.getUserPassword())) {
            options.put("password", connectionInfo.getUserPassword());
        }
        try {
            connection = AdbcNativeConnection.open(driverLib, entrypoint, options);
        } catch (Throwable e) {
            throw new DBException("Can't open ADBC driver '" + driverLib + "'", e);
        }
        info = new AdbcDataSourceInfo(driverLib);
    }

    @NotNull
    public AdbcConnection getAdbcConnection() throws DBCException {
        if (connection == null) {
            throw new DBCException("ADBC connection is closed");
        }
        return connection.getConnection();
    }

    /**
     * Runs native calls that start a query, fetch rows or read metadata, one thread at a time. ADBC leaves it to the
     * client to serialize access to a connection, and DuckDB fails with "connection has an open result" when two threads
     * start work on it at once (for example, a query and the SQL editor's background metadata lookup).
     * <p>
     * The lock covers only the calls themselves, never the lifetime of a result set: DBeaver reads metadata while a
     * result set is still open. Waiting ends when the monitor is cancelled.
     *
     * @param statement statement that the calls work for, which {@link #cancelRunning} may interrupt; null for metadata
     */
    <T> T callExclusively(
        @NotNull DBRProgressMonitor monitor,
        @Nullable AdbcStatement statement,
        @NotNull ConnectionCall<T> call
    ) throws Exception {
        while (!connectionLock.tryLock(LOCK_POLL_MS, TimeUnit.MILLISECONDS)) {
            if (monitor.isCanceled()) {
                throw new DBCException("Cancelled while waiting for the ADBC connection");
            }
        }
        try {
            setRunningStatement(statement);
            // A cancel that came before the line above found nothing to interrupt
            if (statement != null && monitor.isCanceled()) {
                throw new DBCException("Cancelled while waiting for the ADBC connection");
            }
            return call.run(getAdbcConnection());
        } finally {
            setRunningStatement(null);
            connectionLock.unlock();
        }
    }

    private void setRunningStatement(@Nullable AdbcStatement statement) {
        synchronized (runningLock) {
            runningStatement = statement;
        }
    }

    /**
     * Interrupts the native call in progress if it works for a matching statement. DuckDB interrupts whatever runs on
     * the connection, so cancelling a statement that is waiting or idle would stop another one. Holding
     * {@code runningLock} keeps the next call from starting before the interrupt is sent.
     */
    void cancelRunning(@NotNull Predicate<AdbcStatement> filter) throws AdbcException {
        synchronized (runningLock) {
            if (runningStatement != null && filter.test(runningStatement)) {
                runningStatement.cancelNative();
            }
        }
    }

    @NotNull
    @Override
    public DBPDataSourceInfo getInfo() {
        return info == null ? new AdbcDataSourceInfo("?") : info;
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
        return connection != null;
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
        if (connection != null) {
            try {
                connection.close();
            } catch (Exception e) {
                log.debug("Error closing ADBC connection", e);
            }
            connection = null;
        }
        catalogs = null;
        QMUtils.getDefaultHandler().handleContextClose(this);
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

    @Association
    public List<AdbcCatalog> getCatalogs(@NotNull DBRProgressMonitor monitor) throws DBException {
        List<AdbcCatalog> cached = catalogs;
        if (cached != null) {
            return cached;
        }
        try {
            return callExclusively(monitor, null, adbc -> {
                // Another thread may have read them while this one waited
                List<AdbcCatalog> result = catalogs;
                if (result == null) {
                    result = new ArrayList<>();
                    for (AdbcObjects.CatalogInfo catalogInfo : AdbcObjects.readTables(adbc)) {
                        result.add(new AdbcCatalog(this, catalogInfo));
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
