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
import org.jkiss.dbeaver.model.DBValueFormatting;
import org.jkiss.dbeaver.model.data.DBDContentCached;
import org.jkiss.dbeaver.model.data.DBDContentStorage;
import org.jkiss.dbeaver.model.data.DBDDisplayFormat;
import org.jkiss.dbeaver.model.data.DBDValueCloneable;
import org.jkiss.dbeaver.model.exec.DBCException;
import org.jkiss.dbeaver.model.exec.DBCExecutionContext;
import org.jkiss.dbeaver.model.impl.data.AbstractContent;
import org.jkiss.dbeaver.model.runtime.DBRProgressMonitor;
import org.jkiss.dbeaver.utils.MimeTypes;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.util.Arrays;

/**
 * Binary value held in memory. DBeaver's value panel, content editors and exports work on {@code DBDContent}, not on raw
 * {@code byte[]}. This is the ADBC counterpart of {@code JDBCContentBytes}, which is tied to JDBC sessions.
 */
public class AdbcContentBytes extends AbstractContent implements DBDContentStorage, DBDContentCached, DBDValueCloneable {

    private final byte[] originalData;
    private byte[] data;

    AdbcContentBytes(@NotNull DBCExecutionContext executionContext, @Nullable byte[] data) {
        super(executionContext);
        this.originalData = data;
        this.data = data;
    }

    private AdbcContentBytes(@NotNull AdbcContentBytes copyFrom) {
        super(copyFrom);
        this.originalData = copyFrom.originalData;
        this.data = copyFrom.data;
    }

    @NotNull
    @Override
    public InputStream getContentStream() {
        return new ByteArrayInputStream(data == null ? new byte[0] : data);
    }

    @NotNull
    @Override
    public Reader getContentReader() throws IOException {
        return new InputStreamReader(getContentStream(), getCharset());
    }

    @Override
    public long getContentLength() {
        return data == null ? 0 : data.length;
    }

    @NotNull
    @Override
    public String getCharset() {
        return DBValueFormatting.getDefaultBinaryFileEncoding(getDataSource());
    }

    @NotNull
    @Override
    public String getContentType() {
        return MimeTypes.OCTET_STREAM;
    }

    @NotNull
    @Override
    public DBDContentStorage getContents(@NotNull DBRProgressMonitor monitor) {
        return this;
    }

    @Override
    public boolean updateContents(@NotNull DBRProgressMonitor monitor, @Nullable DBDContentStorage storage) throws DBException {
        if (storage == null) {
            data = null;
        } else {
            try (InputStream stream = storage.getContentStream()) {
                data = stream.readAllBytes();
            } catch (IOException e) {
                throw new DBCException("Error reading content", e);
            }
        }
        modified = true;
        return false;
    }

    @Override
    public void resetContents() {
        data = originalData;
        modified = false;
    }

    @Nullable
    @Override
    public byte[] getRawValue() {
        return data;
    }

    @Nullable
    @Override
    public Object getCachedValue() {
        return data;
    }

    @Override
    public boolean isNull() {
        return data == null;
    }

    @Override
    public void release() {
        data = originalData;
    }

    @Nullable
    @Override
    public String getDisplayString(@NotNull DBDDisplayFormat format) {
        return data == null ? null : DBValueFormatting.formatBinaryString(getDataSource(), data, format);
    }

    @NotNull
    @Override
    public DBDContentStorage cloneStorage(@NotNull DBRProgressMonitor monitor) {
        return cloneValue(monitor);
    }

    @NotNull
    @Override
    public AdbcContentBytes cloneValue(@NotNull DBRProgressMonitor monitor) {
        return new AdbcContentBytes(this);
    }

    @Override
    public boolean equals(Object obj) {
        return obj instanceof AdbcContentBytes other && Arrays.equals(data, other.data);
    }

    @Override
    public int hashCode() {
        return Arrays.hashCode(data);
    }
}
