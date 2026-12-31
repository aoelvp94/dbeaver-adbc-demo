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
import org.apache.arrow.vector.ipc.ArrowReader;
import org.apache.arrow.vector.util.TransferPair;
import org.jkiss.code.NotNull;
import org.jkiss.dbeaver.Log;
import org.jkiss.dbeaver.ext.adbc.arrow.ArrowValues;
import org.jkiss.dbeaver.ext.adbc.arrow.ShortDecimals;
import org.jkiss.dbeaver.model.exec.DBCException;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * The batches of a result. They come from the driver one at a time, unless {@link #save()} has read the rest of them.
 */
class AdbcBatches implements AutoCloseable {

    private static final Log log = Log.getLog(AdbcBatches.class);

    private final ArrowReader reader;
    private final Deque<VectorSchemaRoot> saved = new ArrayDeque<>();
    private VectorSchemaRoot current;
    private boolean detached;
    private boolean closed;
    private Exception error;

    AdbcBatches(@NotNull ArrowReader reader) throws IOException {
        this.reader = reader;
        this.current = reader.getVectorSchemaRoot();
        ShortDecimals.prepare(current);
    }

    @NotNull
    ArrowReader getReader() {
        return reader;
    }

    synchronized int getRowCount() {
        return current.getRowCount();
    }

    /** Moves to the next batch. Returns false if there is none. */
    synchronized boolean next() throws Exception {
        if (closed) {
            return false;
        }
        if (!detached) {
            return reader.loadNextBatch();
        }
        if (saved.isEmpty()) {
            if (error != null) {
                throw error;
            }
            return false;
        }
        current.close();
        current = saved.remove();
        return true;
    }

    /** Converts values of the current batch. */
    @NotNull
    synchronized Object[] readColumn(int column, int firstRow, int rowCount) throws DBCException {
        if (closed) { // the memory is no longer there
            throw new DBCException("ADBC connection or result is closed");
        }
        return ArrowValues.readColumn(current.getVector(column), firstRow, rowCount, reader);
    }

    /**
     * Reads the remaining batches into memory, for a driver that drops them when other work starts on the connection.
     * Another thread may be reading values of the current batch. An error is reported after the rows that came before it.
     */
    synchronized void save() {
        if (closed || detached) {
            return;
        }
        VectorSchemaRoot root = current;
        current = take(root);
        detached = true;
        try {
            while (reader.loadNextBatch()) {
                saved.add(take(root));
            }
        } catch (Exception e) {
            error = e;
        }
    }

    @NotNull
    private static VectorSchemaRoot take(@NotNull VectorSchemaRoot root) {
        List<FieldVector> vectors = new ArrayList<>();
        for (FieldVector vector : root.getFieldVectors()) {
            // With the field: without it, some vectors lose their metadata, which says that 16 bytes are a UUID
            TransferPair transfer = vector.getTransferPair(vector.getField(), vector.getAllocator());
            transfer.transfer();
            vectors.add((FieldVector) transfer.getTo());
        }
        return new VectorSchemaRoot(root.getSchema().getFields(), vectors, root.getRowCount());
    }

    @Override
    public synchronized void close() {
        if (closed) {
            return;
        }
        closed = true;
        if (detached) {
            current.close();
            saved.forEach(VectorSchemaRoot::close);
            saved.clear();
        }
        try {
            reader.close();
        } catch (IOException e) {
            log.debug("Error closing Arrow reader", e);
        }
    }
}
