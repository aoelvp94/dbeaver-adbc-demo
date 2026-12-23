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
import org.jkiss.dbeaver.model.DBPDataSource;
import org.jkiss.dbeaver.model.DBValueFormatting;
import org.jkiss.dbeaver.model.data.DBDContent;
import org.jkiss.dbeaver.model.data.DBDContentStorage;
import org.jkiss.dbeaver.model.data.DBDContentValueHandler;
import org.jkiss.dbeaver.model.data.DBDDisplayFormat;
import org.jkiss.dbeaver.model.data.DBDValueCloneable;
import org.jkiss.dbeaver.model.exec.DBCException;
import org.jkiss.dbeaver.model.exec.DBCResultSet;
import org.jkiss.dbeaver.model.exec.DBCSession;
import org.jkiss.dbeaver.model.impl.data.DefaultValueHandler;
import org.jkiss.dbeaver.model.runtime.DBRProgressMonitor;
import org.jkiss.dbeaver.model.struct.DBSTypedObject;
import org.jkiss.dbeaver.utils.MimeTypes;

import java.io.IOException;
import java.io.InputStream;
import java.io.Writer;

/**
 * Presents binary columns to DBeaver as {@link DBDContent}.
 */
public class AdbcContentValueHandler extends DefaultValueHandler implements DBDContentValueHandler {

    public static final AdbcContentValueHandler INSTANCE = new AdbcContentValueHandler();

    @NotNull
    @Override
    public String getValueContentType(@NotNull DBSTypedObject attribute) {
        return MimeTypes.OCTET_STREAM;
    }

    @Override
    public Object fetchValueObject(
        @NotNull DBCSession session,
        @NotNull DBCResultSet resultSet,
        @NotNull DBSTypedObject type,
        int index
    ) throws DBCException {
        return getValueFromObject(session, type, resultSet.getAttributeValue(index), false, false);
    }

    @Override
    public Object getValueFromObject(
        @NotNull DBCSession session,
        @NotNull DBSTypedObject type,
        @Nullable Object object,
        boolean copy,
        boolean validateValue
    ) throws DBCException {
        if (object == null || object instanceof byte[]) {
            return new AdbcContentBytes(session.getExecutionContext(), (byte[]) object);
        } else if (object instanceof String string) {
            // Clipboard and filter values arrive as text in the display format
            return new AdbcContentBytes(
                session.getExecutionContext(),
                DBValueFormatting.getBinaryPresentation(session.getDataSource()).toBytes(string));
        } else if (copy && object instanceof DBDValueCloneable cloneable) {
            return cloneable.cloneValue(session.getProgressMonitor());
        }
        return object;
    }

    @NotNull
    @Override
    public String getValueDisplayString(@NotNull DBSTypedObject column, @Nullable Object value, @NotNull DBDDisplayFormat format) {
        String display = value instanceof DBDContent content ? content.getDisplayString(format) : null;
        return display != null ? display : super.getValueDisplayString(column, value instanceof DBDContent ? null : value, format);
    }

    @Override
    public void writeStreamValue(
        @NotNull DBRProgressMonitor monitor,
        @NotNull DBPDataSource dataSource,
        @NotNull DBSTypedObject type,
        @NotNull DBDContent object,
        @NotNull Writer writer
    ) throws DBCException, IOException {
        DBDContentStorage storage = object.isNull() ? null : object.getContents(monitor);
        if (storage == null) {
            writer.write("NULL");
            return;
        }
        try (InputStream stream = storage.getContentStream()) {
            byte[] bytes = stream.readAllBytes();
            writer.write(dataSource.getSQLDialect().getNativeBinaryFormatter().toString(bytes, 0, bytes.length));
        }
    }
}
