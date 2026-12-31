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
import org.jkiss.dbeaver.DBException;
import org.jkiss.dbeaver.model.DBPDataKind;
import org.jkiss.dbeaver.model.DBPEvaluationContext;
import org.jkiss.dbeaver.model.DBUtils;
import org.jkiss.dbeaver.model.data.DBDContent;
import org.jkiss.dbeaver.model.data.DBDDisplayFormat;
import org.jkiss.dbeaver.model.data.DBDValueHandler;
import org.jkiss.dbeaver.model.exec.*;
import org.jkiss.dbeaver.model.impl.data.ExecuteBatchImpl;
import org.jkiss.dbeaver.model.impl.sql.BaseInsertMethod;
import org.jkiss.dbeaver.model.sql.SQLConstants;
import org.jkiss.dbeaver.model.sql.SQLDialect;
import org.jkiss.dbeaver.model.sql.SQLUtils;
import org.jkiss.dbeaver.model.struct.DBSAttributeBase;
import org.jkiss.dbeaver.model.struct.DBSDataManipulator;
import org.jkiss.dbeaver.utils.ContentUtils;
import org.jkiss.utils.ArrayUtils;
import org.jkiss.utils.CommonUtils;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.Temporal;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Inserts, updates or deletes rows. The values are part of the SQL, as the drivers differ in which parameters they take.
 */
class AdbcRowChanges extends ExecuteBatchImpl {

    enum Kind { INSERT, UPDATE, DELETE }

    private static final int INSERT_ROWS = 1000;
    private static final int INSERT_LENGTH = 1024 * 1024;

    private static final Pattern DIGITS = Pattern.compile("\\d+");
    private static final Pattern UTC_TIME = Pattern.compile("\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d[\\d:.]*Z");
    private static final Pattern NO_SECONDS = Pattern.compile("(\\d{4}-\\d\\d-\\d\\dT\\d\\d:\\d\\d)(Z|[+-]\\d\\d:\\d\\d)?");
    private static final Pattern EXPONENT = Pattern.compile("[+-]?\\d+(?:\\.\\d+)?[eE][+-]?\\d{1,2}");
    private static final Pattern INTERVAL = Pattern.compile(
        "P(?:(-?\\d+)Y)?(?:(-?\\d+)M)?(?:(-?\\d+)D)? PT(?:(-?\\d+)H)?(?:(-?\\d+)M)?(?:(-?[\\d.]+)S)?");
    private static final String[] INTERVAL_UNITS = {"years", "months", "days", "hours", "minutes", "seconds"};

    private final AdbcTable table;
    private final Kind kind;
    // The first ones get new values, the others find the row
    private final int changed;
    private final DBCExecutionSource source;

    AdbcRowChanges(
        @NotNull AdbcTable table,
        @NotNull Kind kind,
        @NotNull DBSAttributeBase[] changedAttributes,
        @NotNull DBSAttributeBase[] keyAttributes,
        @NotNull DBCExecutionSource source
    ) {
        super(ArrayUtils.concatArrays(changedAttributes, keyAttributes), null, false);
        this.table = table;
        this.kind = kind;
        this.changed = changedAttributes.length;
        this.source = source;
    }

    /** Puts many rows in each INSERT. Each one runs on its own, so a failed one leaves the rows of those before it. */
    @NotNull
    @Override
    public DBCStatistics execute(@NotNull DBCSession session, @NotNull Map<String, Object> options) throws DBException {
        Object method = options.get(DBSDataManipulator.OPTION_INSERT_REPLACE_METHOD);
        if (method != null && !(method instanceof BaseInsertMethod)) {
            throw new DBCException("ADBC connections cannot replace or ignore rows that exist already");
        }
        if (kind != Kind.INSERT || values.size() < 2) {
            return super.execute(session, options);
        }
        int maxRows = CommonUtils.toBoolean(options.get(DBSDataManipulator.OPTION_DISABLE_BATCHES)) ? 1 : INSERT_ROWS;
        DBDValueHandler[] handlers = new DBDValueHandler[attributes.length];
        for (int i = 0; i < handlers.length; i++) {
            handlers[i] = DBUtils.findValueHandler(session, attributes[i]);
        }
        DBCStatistics statistics = new DBCStatistics();
        try {
            StringBuilder query = new StringBuilder();
            String start = "";
            int rows = 0;
            for (Object[] row : values) {
                if (session.getProgressMonitor().isCanceled()) {
                    return statistics; // without the rows collected so far
                }
                // A NULL is left out, so that the column gets its default. Rows with others need another statement
                String rowStart = insertInto(row);
                if (rows > 0 && (rows >= maxRows || query.length() >= INSERT_LENGTH || !rowStart.equals(start))) {
                    insert(session, query.toString(), statistics);
                    query.setLength(0);
                    rows = 0;
                }
                start = rowStart;
                query.append(rows++ == 0 ? start : ",\n").append(rowValues(session, handlers, row));
            }
            insert(session, query.toString(), statistics);
        } finally {
            values.clear();
        }
        return statistics;
    }

    private void insert(@NotNull DBCSession session, @NotNull String query, @NotNull DBCStatistics statistics) throws DBException {
        try (DBCStatement statement = prepare(session, query)) {
            long start = System.currentTimeMillis();
            statement.executeStatement();
            statistics.addExecuteTime(System.currentTimeMillis() - start);
            statistics.addStatementsCount();
            statistics.addRowsUpdated(Math.max(0, statement.getUpdateRowCount()));
            if (statistics.getQueryText() == null) {
                statistics.setQueryText(query);
            }
        }
    }

    @NotNull
    @Override
    protected DBCStatement prepareStatement(
        @NotNull DBCSession session,
        DBDValueHandler[] handlers,
        Object[] row,
        Map<String, Object> options
    ) throws DBCException {
        StringBuilder query = new StringBuilder();
        if (kind == Kind.INSERT) {
            query.append(insertInto(row)).append(rowValues(session, handlers, row));
        } else {
            query.append(kind == Kind.DELETE ? "DELETE FROM " : "UPDATE ").append(tableName());
            for (int i = 0; i < changed; i++) {
                query.append(i == 0 ? "\nSET " : ", ").append(name(i)).append(" = ").append(literal(session, i, handlers[i], row[i], false));
            }
            for (int i = changed; i < attributes.length; i++) {
                query.append(i == changed ? "\nWHERE " : " AND ").append(name(i));
                if (!DBUtils.isNullValue(row[i])) {
                    query.append(" = ").append(literal(session, i, handlers[i], row[i], true));
                } else if (table.isPrimaryKey(attributes[i].getName())) {
                    // SQLite allows this, in more than one row
                    throw new DBCException("The primary key is NULL, so it does not identify the row");
                } else {
                    query.append(" IS NULL");
                }
            }
        }
        return prepare(session, query.toString());
    }

    @Override
    protected void bindStatement(@NotNull DBDValueHandler[] handlers, @NotNull DBCStatement statement, Object[] row) {
        // the values are in the SQL
    }

    @NotNull
    private DBCStatement prepare(@NotNull DBCSession session, @NotNull String query) {
        AdbcStatement statement = AdbcStatement.forUpdate((AdbcSession) session, query);
        statement.setStatementSource(source);
        return statement;
    }

    @NotNull
    private String insertInto(@NotNull Object[] row) {
        List<String> names = new ArrayList<>();
        for (int i : insertedColumns(row)) {
            names.add(name(i));
        }
        return "INSERT INTO " + tableName() + " (" + String.join(", ", names) + ")\nVALUES ";
    }

    @NotNull
    private String rowValues(@NotNull DBCSession session, @NotNull DBDValueHandler[] handlers, @NotNull Object[] row) throws DBCException {
        List<String> literals = new ArrayList<>();
        for (int i : insertedColumns(row)) {
            literals.add(literal(session, i, handlers[i], row[i], false));
        }
        return "(" + String.join(", ", literals) + ")";
    }

    /** The columns with a value, or all of them if there is none. */
    @NotNull
    private static List<Integer> insertedColumns(@NotNull Object[] row) {
        List<Integer> all = new ArrayList<>();
        List<Integer> used = new ArrayList<>();
        for (int i = 0; i < row.length; i++) {
            all.add(i);
            if (!DBUtils.isNullValue(row[i])) {
                used.add(i);
            }
        }
        return used.isEmpty() ? all : used;
    }

    @NotNull
    private String tableName() {
        return table.getFullyQualifiedName(DBPEvaluationContext.DML);
    }

    @NotNull
    private String name(int column) {
        return DBUtils.getQuotedIdentifier(table.getDataSource(), attributes[column].getName());
    }

    /** Text can come from an imported file, so it always gets quotes. The database makes a number or date of it. */
    @NotNull
    private String literal(
        @NotNull DBCSession session,
        int column,
        @NotNull DBDValueHandler handler,
        @Nullable Object value,
        boolean condition
    ) throws DBCException {
        if (DBUtils.isNullValue(value)) {
            return SQLConstants.NULL_VALUE;
        }
        DBSAttributeBase attribute = attributes[column];
        AdbcDataSource dataSource = table.getDataSource();
        SQLDialect dialect = dataSource.getSQLDialect();
        if (attribute.getDataKind() == DBPDataKind.BINARY && !(value instanceof DBDContent)) {
            value = handler.getValueFromObject(session, attribute, value, false, false);
        }
        try {
            if (value instanceof DBDContent content && ContentUtils.isTextContent(content)) {
                return dialect.getQuotedString(CommonUtils.notEmpty(ContentUtils.getContentStringValue(session.getProgressMonitor(), content)));
            }
            if (value instanceof DBDContent content) {
                try (InputStream stream = content.getContents(session.getProgressMonitor()).getContentStream()) {
                    return dataSource.getBinaryLiteral(stream.readAllBytes(), attribute.getTypeName());
                }
            }
        } catch (DBCException e) {
            throw e;
        } catch (DBException | IOException e) {
            throw new DBCException("Cannot read the value of column '" + attribute.getName() + "'", e);
        }
        if (value instanceof byte[] bytes) { // SQLite has them in any column
            return dataSource.getBinaryLiteral(bytes, attribute.getTypeName());
        }
        if (attribute.getDataKind().isComplex() && !(value instanceof CharSequence)) {
            throw new DBCException("Cannot write the type of column '" + attribute.getName() + "' (" + attribute.getTypeName() + ")");
        }
        if (value instanceof BigDecimal decimal && attribute.getDataKind() == DBPDataKind.NUMERIC && !"money".equals(attribute.getTypeName())) {
            return decimal.toPlainString(); // with an exponent, a database may read it as a double
        }
        if (value instanceof Double number && number.isInfinite() && dataSource.isSQLite()) {
            return number > 0 ? "9e999" : "-9e999"; // it has no name for it
        }
        if (value instanceof OffsetDateTime time && dataSource.isMySQL()) {
            value = time.withOffsetSameInstant(ZoneOffset.UTC).toLocalDateTime(); // MariaDB and older versions of MySQL take no offset
        }
        if (value instanceof Number || value instanceof Boolean || value instanceof Temporal) {
            return SQLUtils.convertValueToSQL(dataSource, attribute, handler, value, DBDDisplayFormat.NATIVE, condition);
        }
        if (value.getClass() == Date.class) {
            value = new Timestamp(((Date) value).getTime()); // without the name of the day
        }
        String text = value.toString();
        if (dataSource.isMySQL() && "BIT".equals(attribute.getTypeName()) && DIGITS.matcher(text).matches()) {
            return text; // in quotes it would be the bytes of the text
        }
        if (dataSource.isMySQL() && UTC_TIME.matcher(text).matches()) {
            text = text.substring(0, text.length() - 1);
        }
        if (dataSource.isSqlServer()) {
            text = sqlServerText(attribute, text);
        }
        return dialect.getQuotedString("INTERVAL".equals(attribute.getTypeName()) ? intervalText(text) : text);
    }

    /** SQL Server reads a date with a T only with seconds, which Java leaves out if they are zero, and no exponent for a DECIMAL. */
    @NotNull
    private static String sqlServerText(@NotNull DBSAttributeBase attribute, @NotNull String text) {
        if (attribute.getDataKind() == DBPDataKind.DATETIME) {
            Matcher time = NO_SECONDS.matcher(text);
            return time.matches() ? time.group(1) + ":00" + CommonUtils.notEmpty(time.group(2)) : text;
        }
        boolean decimal = attribute.getDataKind() == DBPDataKind.NUMERIC && !Set.of("FLOAT", "REAL").contains(attribute.getTypeName());
        return decimal && EXPONENT.matcher(text).matches() ? new BigDecimal(text).toPlainString() : text;
    }

    /** Arrow shows an interval as P1D PT2H. DuckDB reads only the form with words. */
    @NotNull
    private static String intervalText(@NotNull String text) {
        Matcher parts = INTERVAL.matcher(text);
        if (!parts.matches()) {
            return text;
        }
        StringJoiner result = new StringJoiner(" ");
        for (int i = 0; i < INTERVAL_UNITS.length; i++) {
            if (parts.group(i + 1) != null) {
                result.add(parts.group(i + 1) + " " + INTERVAL_UNITS[i]);
            }
        }
        return result.toString();
    }
}
