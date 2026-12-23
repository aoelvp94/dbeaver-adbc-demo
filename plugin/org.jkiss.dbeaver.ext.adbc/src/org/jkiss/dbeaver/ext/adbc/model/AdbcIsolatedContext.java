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

import org.jkiss.code.NotNull;
import org.jkiss.dbeaver.model.exec.DBCExecutionPurpose;
import org.jkiss.dbeaver.model.exec.DBCInvalidatePhase;
import org.jkiss.dbeaver.model.exec.DBCSession;
import org.jkiss.dbeaver.model.impl.AbstractExecutionContext;
import org.jkiss.dbeaver.model.runtime.DBRProgressMonitor;

/**
 * Context that DBeaver opens for one job (an export, a SQL editor) and closes when the job is done.
 * It runs on the data source's ADBC connection, because temporary tables, uncommitted changes and SQLite in-memory
 * databases are not visible from a second one. Closing it leaves that connection open.
 */
public class AdbcIsolatedContext extends AbstractExecutionContext<AdbcDataSource, AdbcDataSource> {

    AdbcIsolatedContext(@NotNull AdbcDataSource dataSource, @NotNull String purpose) {
        super(dataSource, purpose);
    }

    @Override
    public boolean isConnected() {
        return dataSource.isConnected() && dataSource.hasIsolatedContext(this);
    }

    @NotNull
    @Override
    public DBCSession openSession(@NotNull DBRProgressMonitor monitor, @NotNull DBCExecutionPurpose purpose, @NotNull String task) {
        return new AdbcSession(monitor, purpose, task, this, dataSource);
    }

    @Override
    public void checkContextAlive(DBRProgressMonitor monitor) {
    }

    @Override
    public void invalidateContext(@NotNull DBRProgressMonitor monitor, @NotNull DBCInvalidatePhase phase) {
    }

    @Override
    public void close() {
        if (dataSource.removeIsolatedContext(this)) {
            closeContext();
        }
    }
}
