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

import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.dictionary.Dictionary;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.apache.arrow.vector.types.pojo.Field;
import org.jkiss.code.NotNull;
import org.jkiss.code.Nullable;
import org.jkiss.dbeaver.Log;
import org.jkiss.dbeaver.model.data.DBDValueMeta;
import org.jkiss.dbeaver.model.exec.*;
import org.jkiss.dbeaver.ext.adbc.arrow.ArrowValues;
import org.jkiss.dbeaver.ext.adbc.arrow.PostgresTypes;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Forward-only result set over an Arrow stream: batches are loaded on demand and split into chunks of rows. Each
 * column of the current chunk is converted to Java objects in one pass the first time a value of that column is read.
 */
public class AdbcResultSet implements DBCResultSet, DBCResultSetMetaData {

    private static final Log log = Log.getLog(AdbcResultSet.class);

    // A batch can hold a whole result (PostgreSQL). Converted at once, all its values would be in memory together
    private static final int CHUNK_ROWS = 8192;

    private final AdbcSession session;
    private final AdbcStatement statement;
    private final ArrowReader reader;
    private final long limit;
    private final int moneyScale;
    private long toSkip;
    private final List<AdbcAttributeMeta> attributes = new ArrayList<>();
    private List<FieldVector> vectors;
    // The converted values of the current chunk, by column
    private Object[][] columns;
    private int chunkStart;
    private int chunkEnd;
    private VectorSchemaRoot root;
    private int batchRow = -1;
    private long fetched;

    AdbcResultSet(
        @NotNull AdbcSession session,
        @NotNull AdbcStatement statement,
        @NotNull ArrowReader reader,
        long offset,
        long limit,
        int moneyScale
    ) throws DBCException {
        this.session = session;
        this.statement = statement;
        this.reader = reader;
        this.toSkip = offset;
        this.limit = limit;
        this.moneyScale = moneyScale;
        try {
            this.root = reader.getVectorSchemaRoot();
        } catch (IOException e) {
            throw new DBCException("Error reading Arrow schema", e);
        }
        int index = 0;
        for (Field field : root.getSchema().getFields()) {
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
            values = columns[index] = ArrowValues.readColumn(vectors.get(index), chunkStart, chunkEnd - chunkStart, reader);
            if (PostgresTypes.isMoney(attributes.get(index).getArrowField())) {
                for (int row = 0; row < values.length; row++) {
                    values[row] = PostgresTypes.money(values[row], moneyScale);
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
            if (columns == null || batchRow + 1 >= root.getRowCount()) {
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

    private boolean loadNextBatch() throws DBCException {
        try {
            if (!session.getDataSource().fetchExclusively(statement, adbc -> reader.loadNextBatch())) {
                return false;
            }
        } catch (DBCException e) {
            throw e;
        } catch (Exception e) {
            throw new DBCException("Error reading Arrow batch", e);
        }
        vectors = root.getFieldVectors();
        startChunk(0);
        batchRow = -1;
        return true;
    }

    private void startChunk(int row) {
        columns = new Object[vectors.size()][];
        chunkStart = row;
        chunkEnd = Math.min(row + CHUNK_ROWS, root.getRowCount());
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
        try {
            session.getDataSource().closeResult(statement, reader);
        } catch (Exception e) {
            log.debug("Error closing Arrow reader", e);
        }
    }
}
