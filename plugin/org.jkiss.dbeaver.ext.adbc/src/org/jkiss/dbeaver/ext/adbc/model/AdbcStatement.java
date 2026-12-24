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

import org.apache.arrow.adbc.core.AdbcException;
import org.apache.arrow.adbc.core.AdbcStatement.QueryResult;
import org.jkiss.code.NotNull;
import org.jkiss.code.Nullable;
import org.jkiss.dbeaver.DBException;
import org.jkiss.dbeaver.Log;
import org.jkiss.dbeaver.model.exec.DBCException;
import org.jkiss.dbeaver.model.exec.DBCResultSet;
import org.jkiss.dbeaver.model.impl.AbstractStatement;
import org.jkiss.dbeaver.model.qm.QMUtils;
import org.jkiss.dbeaver.model.runtime.DBRProgressMonitor;

public class AdbcStatement extends AbstractStatement<AdbcSession> {

    private static final Log log = Log.getLog(AdbcStatement.class);

    private final String query;
    // Read by the thread that cancels
    private volatile org.apache.arrow.adbc.core.AdbcStatement statement;
    private volatile boolean cancelled;
    private QueryResult queryResult;
    private boolean resultSetOpened;
    private long offset;
    private long limit;

    AdbcStatement(@NotNull AdbcSession session, @NotNull String query) {
        super(session);
        this.query = query;
        if (isQMLoggingEnabled()) {
            QMUtils.getDefaultHandler().handleStatementOpen(this);
        }
    }

    @Nullable
    @Override
    public String getQueryString() {
        return query;
    }

    @Override
    public boolean executeStatement() throws DBCException {
        try {
            return getSession().getDataSource().executeExclusively(this, adbc -> {
                statement = adbc.createStatement();
                statement.setSqlQuery(query);
                return null;
            }, adbc -> {
                queryResult = statement.executeQuery();
                return true;
            });
        } catch (DBCException e) {
            throw e;
        } catch (Exception e) {
            throw new DBCException(e.getMessage(), e, getSession().getExecutionContext());
        }
    }

    @Nullable
    @Override
    public DBCResultSet openResultSet() throws DBCException {
        if (queryResult == null) {
            return null;
        }
        resultSetOpened = true;
        return new AdbcResultSet(getSession(), this, queryResult.getReader(), offset, limit);
    }

    @Override
    public long getUpdateRowCount() {
        return queryResult == null ? -1 : queryResult.getAffectedRows();
    }

    @Override
    public boolean nextResults() {
        return false;
    }

    @Override
    public void setLimit(long offset, long limit) {
        this.offset = offset;
        this.limit = limit;
    }

    @Nullable
    @Override
    public Throwable[] getStatementWarnings() {
        return null;
    }

    @Override
    public void setStatementTimeout(int timeout) {
    }

    @Override
    public void setResultsFetchSize(int fetchSize) {
    }

    @Override
    public void cancelBlock(@NotNull DBRProgressMonitor monitor, @Nullable Thread blockThread) throws DBException {
        cancelled = true;
        try {
            getSession().getDataSource().cancelStatements(statement -> statement == this);
        } catch (AdbcException e) {
            throw new DBCException("Error cancelling ADBC statement", e);
        }
    }

    boolean isCancelled() {
        return cancelled || getSession().getProgressMonitor().isCanceled();
    }

    void cancelNative() throws AdbcException {
        org.apache.arrow.adbc.core.AdbcStatement current = statement;
        if (current != null) {
            current.cancel();
        }
    }

    @Override
    public void close() throws DBException {
        try {
            // An opened result set owns the Arrow stream and closes it itself
            if (queryResult != null && !resultSetOpened) {
                getSession().getDataSource().closeResult(this, queryResult);
            }
            if (statement != null) {
                statement.close();
            }
        } catch (Exception e) {
            log.debug("Error closing ADBC statement", e);
        } finally {
            queryResult = null;
            statement = null;
            super.close();
        }
    }
}
