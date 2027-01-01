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
import org.apache.arrow.adbc.core.AdbcStatement;
import org.apache.arrow.adbc.core.AdbcStatusCode;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.Schema;
import org.jkiss.code.NotNull;
import org.jkiss.code.Nullable;
import org.jkiss.dbeaver.DBException;
import org.jkiss.dbeaver.ext.adbc.arrow.AdbcObjects;
import org.jkiss.dbeaver.model.DBPEvaluationContext;
import org.jkiss.dbeaver.model.DBPQualifiedObject;
import org.jkiss.dbeaver.model.DBUtils;
import org.jkiss.dbeaver.model.data.DBDDataFilter;
import org.jkiss.dbeaver.model.data.DBDDataReceiver;
import org.jkiss.dbeaver.model.exec.*;
import org.jkiss.dbeaver.model.meta.Association;
import org.jkiss.dbeaver.model.meta.Property;
import org.jkiss.dbeaver.model.runtime.DBRProgressMonitor;
import org.jkiss.dbeaver.model.DBFetchProgress;
import org.jkiss.dbeaver.model.sql.SQLUtils;
import org.jkiss.dbeaver.model.struct.DBSAttributeBase;
import org.jkiss.dbeaver.model.struct.DBSDataManipulator;
import org.jkiss.dbeaver.model.struct.DBSEntity;
import org.jkiss.dbeaver.model.struct.DBSEntityAssociation;
import org.jkiss.dbeaver.model.struct.DBSEntityConstraint;
import org.jkiss.dbeaver.model.struct.DBSEntityType;
import org.jkiss.utils.CommonUtils;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;

/**
 * A table or view. Its rows can be read, filtered, sorted and counted, and in some databases changed.
 */
public class AdbcTable implements DBSEntity, DBSDataManipulator, DBPQualifiedObject {

    private final AdbcSchema schema;
    private final String name;
    private final String tableType;
    private volatile List<AdbcTableColumn> columns;
    private volatile List<AdbcPrimaryKey> primaryKey;

    AdbcTable(@NotNull AdbcSchema schema, @NotNull AdbcObjects.TableInfo info) {
        this.schema = schema;
        this.name = CommonUtils.notEmpty(info.name());
        this.tableType = info.type();
    }

    @NotNull
    @Override
    @Property(viewable = true, order = 1)
    public String getName() {
        return name;
    }

    @Nullable
    @Property(viewable = true, order = 2)
    public String getTableType() {
        return tableType;
    }

    @Nullable
    @Override
    public String getDescription() {
        return null;
    }

    @Override
    public boolean isPersisted() {
        return true;
    }

    @NotNull
    @Override
    public AdbcSchema getParentObject() {
        return schema;
    }

    @NotNull
    @Override
    public AdbcDataSource getDataSource() {
        return schema.getDataSource();
    }

    @NotNull
    @Override
    public DBSEntityType getEntityType() {
        return tableType != null && tableType.toUpperCase().contains("VIEW") ? DBSEntityType.VIEW : DBSEntityType.TABLE;
    }

    @Association
    @NotNull
    @Override
    public List<AdbcTableColumn> getAttributes(@NotNull DBRProgressMonitor monitor) throws DBException {
        List<AdbcTableColumn> cached = columns;
        if (cached != null) {
            return cached;
        }
        try {
            return getDataSource().callExclusively(monitor, adbc -> {
                // Another thread may have read them while this one waited
                List<AdbcTableColumn> result = columns;
                if (result == null) {
                    String catalogName = schema.getParentObject().getName();
                    Schema arrowSchema;
                    try {
                        // The ClickHouse driver reads only the default database, and has no types such as DateTime.
                        // The SQL Server one fails for a ROWVERSION column, and then waits forever for the next query
                        arrowSchema = getDataSource().isClickHouse() || getDataSource().isSqlServer() ? readResultSchema() : adbc.getTableSchema(
                            catalogName.isEmpty() ? null : catalogName,
                            schema.getName().isEmpty() ? null : schema.getName(),
                            name);
                    } catch (AdbcException e) {
                        if (e.getStatus() != AdbcStatusCode.NOT_IMPLEMENTED) {
                            throw e;
                        }
                        arrowSchema = readResultSchema(); // the Databricks driver
                    }
                    result = new ArrayList<>();
                    int position = 1;
                    for (Field field : arrowSchema.getFields()) {
                        result.add(new AdbcTableColumn(this, field, position++));
                    }
                    columns = result;
                }
                return result;
            });
        } catch (DBException e) {
            throw e;
        } catch (Exception e) {
            throw new DBCException("Error reading schema of table '" + name + "'", e);
        }
    }

    @NotNull
    private Schema readResultSchema() throws Exception {
        String table = getFullyQualifiedName(DBPEvaluationContext.DML);
        String query = getDataSource().isSqlServer() ? "SELECT TOP 0 * FROM " + table : "SELECT * FROM " + table + " LIMIT 0";
        try (AdbcStatement statement = getDataSource().createNativeStatement()) {
            statement.setSqlQuery(query);
            try (AdbcStatement.QueryResult result = statement.executeQuery()) {
                return new Schema(getDataSource().describe(query, result.getReader().getVectorSchemaRoot().getSchema().getFields()));
            }
        }
    }

    @Nullable
    @Override
    public AdbcTableColumn getAttribute(@NotNull DBRProgressMonitor monitor, @NotNull String attributeName) throws DBException {
        return AdbcCatalog.findByName(getAttributes(monitor), attributeName);
    }

    @Nullable
    @Override
    public Collection<? extends DBSEntityConstraint> getConstraints(@NotNull DBRProgressMonitor monitor) throws DBException {
        List<AdbcPrimaryKey> cached = primaryKey;
        if (cached != null || !isEditable()) {
            return cached == null ? Collections.emptyList() : cached;
        }
        List<AdbcTableColumn> all = getAttributes(monitor);
        List<String> names;
        try {
            names = getDataSource().callExclusively(
                monitor, adbc -> getDataSource().readPrimaryKey(schema.getParentObject().getName(), schema.getName(), name));
        } catch (DBException e) {
            throw e;
        } catch (Exception e) {
            throw new DBCException("Error reading the primary key of table '" + name + "'", e);
        }
        List<AdbcTableColumn> keyColumns = all.stream().filter(column -> names.contains(column.getName())).toList();
        // With a column missing, the key would match more rows
        cached = names.isEmpty() || keyColumns.size() != names.size() ? List.of() : List.of(new AdbcPrimaryKey(this, keyColumns));
        primaryKey = cached;
        return cached;
    }

    /** True if the column is in the primary key, once that was read. */
    boolean isPrimaryKey(@NotNull String column) {
        List<AdbcPrimaryKey> key = primaryKey;
        return key != null && key.stream().flatMap(k -> k.getAttributeReferences(null).stream())
            .anyMatch(reference -> reference.getAttribute().getName().equals(column));
    }

    private boolean isEditable() {
        return getEntityType() == DBSEntityType.TABLE && getDataSource().isEditable();
    }

    @Nullable
    @Override
    public Collection<? extends DBSEntityAssociation> getAssociations(@NotNull DBRProgressMonitor monitor) {
        return Collections.emptyList();
    }

    @Nullable
    @Override
    public Collection<? extends DBSEntityAssociation> getReferences(@NotNull DBRProgressMonitor monitor) {
        return Collections.emptyList();
    }

    /** The quoted catalog, schema and table name. SQLite has no schema names; empty parts are left out. */
    @NotNull
    @Override
    public String getFullyQualifiedName(@NotNull DBPEvaluationContext context) {
        return DBUtils.getFullyQualifiedName(
            getDataSource(),
            CommonUtils.nullIfEmpty(schema.getParentObject().getName()),
            CommonUtils.nullIfEmpty(schema.getName()),
            name);
    }

    @NotNull
    @Override
    public String[] getSupportedFeatures() {
        return isEditable()
            ? new String[]{FEATURE_DATA_SELECT, FEATURE_DATA_COUNT, FEATURE_DATA_FILTER,
                FEATURE_DATA_INSERT, FEATURE_DATA_UPDATE, FEATURE_DATA_DELETE, FEATURE_DATA_TRUNCATE}
            : new String[]{FEATURE_DATA_SELECT, FEATURE_DATA_COUNT, FEATURE_DATA_FILTER};
    }

    @NotNull
    @Override
    public DBCStatistics readData(
        @Nullable DBCExecutionSource source,
        @NotNull DBCSession session,
        @NotNull DBDDataReceiver dataReceiver,
        @Nullable DBDDataFilter dataFilter,
        long firstRow,
        long maxRows,
        long flags,
        int fetchSize
    ) throws DBException {
        StringBuilder query = selectFrom("*", dataFilter);
        SQLUtils.appendQueryOrder(getDataSource(), query, null, dataFilter);
        // The database applies the limit. Without it, the PostgreSQL driver reads the whole table before the first row,
        // and DuckDB computes all of an unread result when the next query starts.
        if (maxRows > 0 && getDataSource().isSqlServer()) {
            if (dataFilter == null || !dataFilter.hasOrdering()) {
                query.append("\nORDER BY (SELECT NULL)"); // any order; SQL Server has no OFFSET without one
            }
            query.append("\nOFFSET ").append(Math.max(firstRow, 0)).append(" ROWS FETCH NEXT ").append(maxRows).append(" ROWS ONLY");
        } else if (maxRows > 0) {
            boolean trino = getDataSource().isTrino(); // needs the offset first
            if (firstRow > 0 && trino) {
                query.append("\nOFFSET ").append(firstRow);
            }
            query.append("\nLIMIT ").append(maxRows);
            if (firstRow > 0 && !trino) {
                query.append(" OFFSET ").append(firstRow);
            }
        }
        DBCStatistics statistics = new DBCStatistics();
        statistics.setQueryText(query.toString());
        try (DBCStatement statement = prepare(source, session, query.toString())) {
            if (maxRows <= 0 && firstRow > 0) {
                statement.setLimit(firstRow, 0);
            }
            long startTime = System.currentTimeMillis();
            statement.executeStatement();
            statistics.setExecuteTime(System.currentTimeMillis() - startTime);
            try (DBCResultSet resultSet = statement.openResultSet()) {
                DBDDataReceiver.startFetchWorkflow(dataReceiver, session, resultSet, firstRow, maxRows);
                DBFetchProgress progress = new DBFetchProgress(session.getProgressMonitor());
                while (!progress.isCanceled() && resultSet.nextRow()) {
                    dataReceiver.fetchRow(session, resultSet);
                    progress.monitorRowFetch();
                }
                progress.dumpStatistics(statistics);
            }
        }
        return statistics;
    }

    @Override
    public long countData(
        @NotNull DBCExecutionSource source,
        @NotNull DBCSession session,
        @Nullable DBDDataFilter dataFilter,
        long flags
    ) throws DBException {
        try (DBCStatement statement = prepare(source, session, selectFrom(getDataSource().isSqlServer() ? "COUNT_BIG(*)" : "COUNT(*)", dataFilter).toString())) {
            statement.executeStatement();
            try (DBCResultSet resultSet = statement.openResultSet()) {
                return resultSet.nextRow() ? CommonUtils.toLong(resultSet.getAttributeValue(0)) : 0;
            }
        }
    }

    @NotNull
    @Override
    public ExecuteBatch insertData(
        @NotNull DBCSession session,
        @NotNull DBSAttributeBase[] attributes,
        @Nullable DBDDataReceiver keysReceiver,
        @NotNull DBCExecutionSource source,
        @NotNull Map<String, Object> options
    ) throws DBException {
        return change(AdbcRowChanges.Kind.INSERT, attributes, new DBSAttributeBase[0], source);
    }

    @NotNull
    @Override
    public ExecuteBatch updateData(
        @NotNull DBCSession session,
        @NotNull DBSAttributeBase[] updateAttributes,
        @NotNull DBSAttributeBase[] keyAttributes,
        @Nullable DBDDataReceiver keysReceiver,
        @NotNull DBCExecutionSource source
    ) throws DBException {
        return change(AdbcRowChanges.Kind.UPDATE, updateAttributes, keyAttributes, source);
    }

    @NotNull
    @Override
    public ExecuteBatch deleteData(
        @NotNull DBCSession session,
        @NotNull DBSAttributeBase[] keyAttributes,
        @NotNull DBCExecutionSource source
    ) throws DBException {
        return change(AdbcRowChanges.Kind.DELETE, new DBSAttributeBase[0], keyAttributes, source);
    }

    @NotNull
    private ExecuteBatch change(
        @NotNull AdbcRowChanges.Kind kind,
        @NotNull DBSAttributeBase[] changed,
        @NotNull DBSAttributeBase[] key,
        @NotNull DBCExecutionSource source
    ) throws DBCException {
        checkEditable();
        if (kind != AdbcRowChanges.Kind.INSERT && key.length == 0) {
            throw new DBCException("Table '" + name + "' has no key to find the row with");
        }
        return new AdbcRowChanges(this, kind, changed, key, source);
    }

    private void checkEditable() throws DBCException {
        if (!isEditable()) {
            throw new DBCException("The rows of '" + name + "' can only be read with ADBC");
        }
    }

    @NotNull
    @Override
    public DBCStatistics truncateData(@NotNull DBCSession session, @NotNull DBCExecutionSource source) throws DBException {
        checkEditable();
        String query = (getDataSource().isSQLite() ? "DELETE FROM " : "TRUNCATE TABLE ") + getFullyQualifiedName(DBPEvaluationContext.DML);
        DBCStatistics statistics = new DBCStatistics();
        statistics.setQueryText(query);
        try (var statement = org.jkiss.dbeaver.ext.adbc.model.AdbcStatement.forUpdate((AdbcSession) session, query)) {
            statement.setStatementSource(source);
            statement.executeStatement();
        }
        statistics.addStatementsCount();
        statistics.addExecuteTime();
        return statistics;
    }

    @NotNull
    private StringBuilder selectFrom(@NotNull String columns, @Nullable DBDDataFilter dataFilter) throws DBException {
        StringBuilder query = new StringBuilder("SELECT ").append(columns)
            .append(" FROM ").append(getFullyQualifiedName(DBPEvaluationContext.DML));
        SQLUtils.appendQueryConditions(getDataSource(), query, null, dataFilter);
        return query;
    }

    @NotNull
    private static DBCStatement prepare(@Nullable DBCExecutionSource source, @NotNull DBCSession session, @NotNull String query)
        throws DBCException {
        DBCStatement statement = session.prepareStatement(DBCStatementType.QUERY, query, false, false, false);
        statement.setStatementSource(source);
        return statement;
    }
}
