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

import org.apache.arrow.vector.dictionary.Dictionary;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.apache.arrow.vector.types.pojo.Field;
import org.jkiss.code.NotNull;
import org.jkiss.code.Nullable;
import org.jkiss.dbeaver.model.data.DBDValueMeta;
import org.jkiss.dbeaver.model.exec.*;
import org.jkiss.dbeaver.ext.adbc.arrow.ArrowValues;
import org.jkiss.dbeaver.ext.adbc.arrow.ClickHouseTypes;
import org.jkiss.dbeaver.ext.adbc.arrow.PostgresTypes;
import org.jkiss.dbeaver.ext.adbc.arrow.SqlServerTypes;

import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Forward-only result set over an Arrow stream: batches are loaded on demand and split into chunks of rows. Each
 * column of the current chunk is converted to Java objects in one pass the first time a value of that column is read.
 */
public class AdbcResultSet implements DBCResultSet, DBCResultSetMetaData {

    // A batch can hold a whole result (PostgreSQL). Converted at once, all its values would be in memory together
    private static final int CHUNK_ROWS = 8192;

    private static final Pattern ARROW_ERROR = Pattern.compile("CDataJniException\\{errno=\\d+, message=(.*)}", Pattern.DOTALL);

    private final AdbcSession session;
    private final AdbcStatement statement;
    private final AdbcBatches batches;
    private final long limit;
    private final int moneyScale;
    private long toSkip;
    private final List<AdbcAttributeMeta> attributes = new ArrayList<>();
    // The converted values of the current chunk, by column
    private Object[][] columns;
    private int chunkStart;
    private int chunkEnd;
    private int batchRows;
    private int batchRow = -1;
    private long fetched;

    AdbcResultSet(
        @NotNull AdbcSession session,
        @NotNull AdbcStatement statement,
        @NotNull AdbcBatches batches,
        @NotNull List<Field> fields,
        long offset,
        long limit,
        int moneyScale
    ) {
        this.session = session;
        this.statement = statement;
        this.batches = batches;
        this.toSkip = offset;
        this.limit = limit;
        this.moneyScale = moneyScale;
        int index = 0;
        ArrowReader reader = batches.getReader();
        for (Field field : fields) {
            Dictionary dictionary = ArrowValues.dictionary(field, reader);
            attributes.add(new AdbcAttributeMeta(field, dictionary == null ? field : dictionary.getVector().getField(), index++));
        }
    }

    @NotNull
    @Override
    public DBCSession getSession() {
        return session;
    }

    @NotNull
    @Override
    public DBCStatement getSourceStatement() {
        return statement;
    }

    @Nullable
    @Override
    public Object getAttributeValue(int index) throws DBCException {
        if (columns == null || index < 0 || index >= columns.length) {
            throw new DBCException("Column index " + index + " out of bounds");
        }
        Object[] values = columns[index];
        if (values == null) {
            values = columns[index] = batches.readColumn(index, chunkStart, chunkEnd - chunkStart);
            if (PostgresTypes.isMoney(attributes.get(index).getArrowField())) {
                for (int row = 0; row < values.length; row++) {
                    values[row] = PostgresTypes.money(values[row], moneyScale);
                }
            }
            UnaryOperator<Object> converter = ClickHouseTypes.converter(attributes.get(index).getArrowField());
            if (converter == null) {
                converter = SqlServerTypes.converter(attributes.get(index).getArrowField());
            }
            if (converter != null) {
                for (int row = 0; row < values.length; row++) {
                    values[row] = values[row] == null ? null : converter.apply(values[row]);
                }
            }
        }
        return values[batchRow - chunkStart];
    }

    @Nullable
    @Override
    public Object getAttributeValue(String name) throws DBCException {
        for (AdbcAttributeMeta attribute : attributes) {
            if (attribute.getName().equals(name)) {
                return getAttributeValue(attribute.getOrdinalPosition());
            }
        }
        throw new DBCException("Column '" + name + "' not found");
    }

    @Nullable
    @Override
    public DBDValueMeta getAttributeValueMeta(int index) {
        return null;
    }

    @Nullable
    @Override
    public DBDValueMeta getRowMeta() {
        return null;
    }

    @Override
    public boolean nextRow() throws DBCException {
        while (true) {
            if (limit > 0 && fetched >= limit) {
                return false;
            }
            if (columns == null || batchRow + 1 >= batchRows) {
                if (!loadNextBatch()) {
                    return false;
                }
                continue;
            }
            batchRow++;
            if (batchRow >= chunkEnd) {
                startChunk(batchRow);
            }
            if (toSkip > 0) {
                toSkip--;
                continue;
            }
            fetched++;
            return true;
        }
    }

    /** The driver's own words. Arrow gives them as [errno 5] CDataJniException{errno=5, message=...}. */
    @NotNull
    private static String errorText(@NotNull Exception error) {
        Matcher message = ARROW_ERROR.matcher(String.valueOf(error.getMessage()));
        return message.find() ? message.group(1) : String.valueOf(error.getMessage());
    }

    private boolean loadNextBatch() throws DBCException {
        try {
            if (!session.getDataSource().fetchExclusively(statement, adbc -> batches.next())) {
                return false;
            }
        } catch (Exception e) {
            DBCException error = e instanceof DBCException dbc ? dbc : new DBCException("Error reading the result: " + errorText(e), e);
            statement.reportIncompleteResult(fetched, error);
            throw error;
        }
        batchRows = batches.getRowCount();
        startChunk(0);
        batchRow = -1;
        return true;
    }

    private void startChunk(int row) {
        columns = new Object[attributes.size()][];
        chunkStart = row;
        chunkEnd = Math.min(row + CHUNK_ROWS, batchRows);
    }

    @Override
    public boolean moveTo(int position) throws DBCException {
        throw new DBCException("ADBC result sets are forward-only");
    }

    @NotNull
    @Override
    public DBCResultSetMetaData getMeta() {
        return this;
    }

    @Override
    public List<AdbcAttributeMeta> getAttributes() {
        return attributes;
    }

    @Nullable
    @Override
    public String getResultSetName() {
        return null;
    }

    @Nullable
    @Override
    public Object getFeature(String name) {
        return null;
    }

    @Override
    public void close() {
        session.getDataSource().closeResult(statement, batches);
    }
}
