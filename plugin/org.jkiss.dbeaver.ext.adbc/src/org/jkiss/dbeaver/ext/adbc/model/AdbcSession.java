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
import org.jkiss.code.Nullable;
import org.jkiss.dbeaver.model.exec.*;
import org.jkiss.dbeaver.model.impl.AbstractSession;
import org.jkiss.dbeaver.model.runtime.DBRProgressMonitor;
import org.jkiss.dbeaver.runtime.DBWorkbench;

public class AdbcSession extends AbstractSession {

    private final DBCExecutionContext context;
    private final AdbcDataSource dataSource;

    public AdbcSession(
        @NotNull DBRProgressMonitor monitor,
        @NotNull DBCExecutionPurpose purpose,
        @NotNull String taskTitle,
        @NotNull DBCExecutionContext context,
        @NotNull AdbcDataSource dataSource
    ) {
        super(monitor, purpose, taskTitle);
        this.context = context;
        this.dataSource = dataSource;
    }

    @NotNull
    @Override
    public DBCExecutionContext getExecutionContext() {
        return context;
    }

    @NotNull
    @Override
    public AdbcDataSource getDataSource() {
        return dataSource;
    }

    @NotNull
    @Override
    public AdbcStatement prepareStatement(
        @NotNull DBCStatementType type,
        @NotNull String query,
        boolean scrollable,
        boolean updatable,
        boolean returnGeneratedKeys
    ) {
        return new AdbcStatement(this, query, type);
    }

    @Override
    public void cancelBlock(@NotNull DBRProgressMonitor monitor, @Nullable Thread blockThread) throws DBCException {
        try {
            dataSource.cancel(statement -> statement.getSession() == this);
        } catch (DBCFeatureNotSupportedException e) {
            // DBeaver would show only "Cancel error" for an exception
            DBWorkbench.getPlatformUI().showWarningMessageBox("Query cannot be cancelled", e.getMessage());
        }
    }
}
