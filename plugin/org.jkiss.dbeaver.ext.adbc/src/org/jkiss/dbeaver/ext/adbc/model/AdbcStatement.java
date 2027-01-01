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
import org.apache.arrow.vector.types.pojo.Field;
import org.jkiss.code.NotNull;
import org.jkiss.code.Nullable;
import org.jkiss.dbeaver.DBException;
import org.jkiss.dbeaver.Log;
import org.jkiss.dbeaver.ext.adbc.arrow.AdbcNativeConnection;
import org.jkiss.dbeaver.ext.adbc.arrow.PostgresTypes;
import org.jkiss.dbeaver.ext.adbc.arrow.SqlServerQuery;
import org.jkiss.dbeaver.model.exec.DBCException;
import org.jkiss.dbeaver.model.exec.DBCResultSet;
import org.jkiss.dbeaver.model.exec.DBCStatementType;
import org.jkiss.dbeaver.model.impl.AbstractStatement;
import org.jkiss.dbeaver.model.qm.QMUtils;
import org.jkiss.dbeaver.model.runtime.DBRProgressMonitor;
import org.jkiss.dbeaver.runtime.DBWorkbench;

import java.util.List;
import java.util.regex.Pattern;

public class AdbcStatement extends AbstractStatement<AdbcSession> {

    private static final Log log = Log.getLog(AdbcStatement.class);

    // Optional comments, then a keyword that starts a query
    private static final Pattern SELECT_START = Pattern.compile(
        "(?:\\s|--[^\\n]*\\n|/\\*(?:[^*]|\\*(?!/))*+\\*/)*+(?:SELECT|WITH|VALUES|TABLE)\\b.*",
        Pattern.CASE_INSENSITIVE | Pattern.DOTALL);
    // Not allowed in a subquery, or several statements. May also match in a string or a name; the query then runs as is
    private static final Pattern NOT_IN_SUBQUERY = Pattern.compile(
        ";|\\b(?:INTO|INSERT|UPDATE|DELETE|MERGE)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern SQL_SERVER_CHANGE = Pattern.compile(
        "\\b(?:INTO|INSERT|UPDATE|DELETE|MERGE|EXEC|EXECUTE|FOR\\s+(?:XML|JSON))\\b", Pattern.CASE_INSENSITIVE);
    // Limits that a query may already have, and locks, which come after a limit. May also match in a string or a name
    private static final Pattern HAS_LIMIT = Pattern.compile("\\b(?:LIMIT|TOP|OFFSET|FETCH|FOR)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern QUERY_END = Pattern.compile("[\\s;]+\\z");

    private static final long MANY_ROWS = 10_000;

    private final String query;
    private final String queryId = AdbcNativeConnection.newId();
    // Read by the thread that cancels
    private volatile org.apache.arrow.adbc.core.AdbcStatement statement;
    private volatile boolean cancelled;
    private QueryResult queryResult;
    private List<Field> fields;
    // Read by the thread that starts other work on the connection
    private volatile AdbcBatches batches;
    private boolean resultSetOpened;
    private long offset;
    private long limit;
    private int moneyScale;
    private boolean copy;
    private SqlServerQuery sqlServerQuery;
    private final DBCStatementType type;
    private Throwable warning;
    private boolean update;
    private long updatedRows = -1;

    AdbcStatement(@NotNull AdbcSession session, @NotNull String query, @NotNull DBCStatementType type) {
        super(session);
        this.type = type;
        this.query = query;
        if (isQMLoggingEnabled()) {
            QMUtils.getDefaultHandler().handleStatementOpen(this);
        }
    }

    /** A statement that changes rows and returns none, so that the driver tells how many. */
    @NotNull
    static AdbcStatement forUpdate(@NotNull AdbcSession session, @NotNull String query) {
        AdbcStatement statement = new AdbcStatement(session, query, DBCStatementType.QUERY);
        statement.update = true;
        return statement;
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
                getSession().getDataSource().limitRows(limit <= 0 || getSession().getDataSource().isSqlServer() && !isOnlyRead(query) ? 0 : Math.max(offset, 0) + limit);
                statement = getSession().getDataSource().createNativeStatement(queryId);
                copy = !update && limit <= 0 && getSession().getDataSource().isCopyAllowed() && isCopyable(query);
                if (copy) {
                    AdbcNativeConnection.useCopy(statement);
                    // The line break ends a trailing comment
                    statement.setSqlQuery(QUERY_END.matcher(query).replaceFirst("") + "\n");
                    return null;
                }
                // For a few rows it is not worth the time to ask for the types
                sqlServerQuery = !update && (limit <= 0 || limit >= MANY_ROWS) ? getSession().getDataSource().describeSqlServer(query) : null;
                statement.setSqlQuery(
                    sqlServerQuery != null ? sqlServerQuery.sql() : getSession().getDataSource().isResultBuffered() ? limitRows(query, offset, limit)
                        : getSession().getDataSource().isLimitAppended() ? appendLimit(query, offset, limit) : query);
                return null;
            }, adbc -> {
                if (update) {
                    updatedRows = statement.executeUpdate().getAffectedRows();
                    return false;
                }
                queryResult = executeQuery();
                fields = getSession().getDataSource().describe(query, queryResult.getReader().getVectorSchemaRoot().getSchema().getFields());
                if (sqlServerQuery != null) {
                    fields = sqlServerQuery.describe(fields);
                }
                batches = new AdbcBatches(queryResult.getReader());
                getSession().getDataSource().addResult(batches);
                if (getSession().getDataSource().isResultBuffered()
                    && fields.stream().anyMatch(PostgresTypes::isMoney)) {
                    batches.save(); // reading the scale runs another query
                    moneyScale = getSession().getDataSource().readMoneyScale();
                }
                return true;
            });
        } catch (DBCException e) {
            throw e;
        } catch (Exception e) {
            throw new DBCException(e.getMessage(), e, getSession().getExecutionContext());
        }
    }

    @NotNull
    private QueryResult executeQuery() throws AdbcException {
        try {
            return statement.executeQuery();
        } catch (AdbcException e) {
            if (sqlServerQuery == null || isCancelled() || !String.valueOf(e.getMessage()).contains("RESULT SETS")) {
                throw e;
            }
            log.debug("SQL Server did not convert the decimals of a query", e);
            sqlServerQuery = null;
            statement.setSqlQuery(query);
            return statement.executeQuery();
        }
    }

    /** False for a statement that may change rows, or whose result is a text made of all rows. May be false for others. */
    private static boolean isOnlyRead(@NotNull String query) {
        return SELECT_START.matcher(query).matches() && !SQL_SERVER_CHANGE.matcher(query).find();
    }

    /** True if PostgreSQL accepts the query in {@code COPY (...) TO STDOUT}. May be false for some that it accepts. */
    private static boolean isCopyable(@NotNull String query) {
        String body = QUERY_END.matcher(query).replaceFirst("");
        return SELECT_START.matcher(body).matches() && !NOT_IN_SUBQUERY.matcher(body).find();
    }

    /** True if PostgreSQL sends the result while it is read. */
    boolean isCopy() {
        return copy;
    }

    /**
     * Adds the row limit to a query, for a driver that would read all rows before it returns the first one. The
     * offset stays with {@link AdbcResultSet}. A query that may not work as a subquery is returned unchanged.
     */
    @NotNull
    static String limitRows(@NotNull String query, long offset, long limit) {
        if (limit <= 0) {
            return query;
        }
        String body = QUERY_END.matcher(query).replaceFirst("");
        if (!SELECT_START.matcher(body).matches() || NOT_IN_SUBQUERY.matcher(body).find()) {
            return query;
        }
        // The line break ends a trailing comment
        return "SELECT * FROM (" + body + "\n) q LIMIT " + (Math.max(offset, 0) + limit);
    }

    /**
     * Adds the row limit at the end of a Redshift, Trino, Spark, GizmoSQL or BigQuery query. The Redshift driver receives all rows of a result
     * before it closes it, Spark collects them before it sends the first one, and with Trino the plugin may have to keep the
     * rest of a result in memory. They do not promise to keep the order of a subquery, so the query must not become one. A query that may
     * already have a limit is returned unchanged.
     */
    @NotNull
    static String appendLimit(@NotNull String query, long offset, long limit) {
        String body = QUERY_END.matcher(query).replaceFirst("");
        if (limit <= 0 || !SELECT_START.matcher(body).matches() || NOT_IN_SUBQUERY.matcher(body).find() || HAS_LIMIT.matcher(body).find()) {
            return query;
        }
        return body + "\nLIMIT " + (Math.max(offset, 0) + limit);
    }

    @Nullable
    @Override
    public DBCResultSet openResultSet() throws DBCException {
        if (batches == null) {
            return null;
        }
        resultSetOpened = true;
        return new AdbcResultSet(getSession(), this, batches, fields, offset, limit, moneyScale);
    }

    @Override
    public long getUpdateRowCount() {
        return update ? updatedRows : queryResult == null ? -1 : queryResult.getAffectedRows();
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
        Throwable[] warnings = warning == null ? null : new Throwable[]{warning};
        warning = null;
        return warnings;
    }

    /**
     * Tells the user that a result ended early. If some rows were read, DBeaver's SQL editor shows them as if they were
     * all: it writes the error only to its log. The data tab and exports show it themselves.
     */
    void reportIncompleteResult(long rows, @NotNull DBCException error) {
        if (rows == 0 || isCancelled() || type != DBCStatementType.SCRIPT || !getSession().getPurpose().isUser()) {
            return;
        }
        String message = "The result is incomplete. The error came after " + rows + " rows:\n\n" + error.getMessage();
        warning = new DBCException(message, error); // for the output panel
        DBWorkbench.getPlatformUI().showWarningMessageBox("Incomplete result", message);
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
        getSession().getDataSource().cancel(statement -> statement == this);
    }

    boolean isCancelled() {
        return cancelled || getSession().getProgressMonitor().isCanceled();
    }

    /** Reads the rest of the result into memory, before other work on the connection makes the driver drop it. */
    void saveResult() {
        AdbcBatches current = batches;
        if (current != null) {
            current.save();
        }
    }

    void cancelNative() throws AdbcException {
        org.apache.arrow.adbc.core.AdbcStatement current = statement;
        if (current != null) {
            getSession().getDataSource().cancelNative(current, queryId);
        }
    }

    @Override
    public void close() throws DBException {
        try {
            // An opened result set owns the Arrow stream and closes it itself
            if (batches != null && !resultSetOpened) {
                getSession().getDataSource().closeResult(this, batches);
            }
            if (statement != null) {
                getSession().getDataSource().closeNativeStatement(statement);
            }
        } catch (Exception e) {
            log.debug("Error closing ADBC statement", e);
        } finally {
            queryResult = null;
            batches = null;
            statement = null;
            super.close();
        }
    }
}
