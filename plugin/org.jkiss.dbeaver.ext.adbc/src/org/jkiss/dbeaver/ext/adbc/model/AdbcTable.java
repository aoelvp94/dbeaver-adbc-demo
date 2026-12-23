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

import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.Schema;
import org.jkiss.code.NotNull;
import org.jkiss.code.Nullable;
import org.jkiss.dbeaver.DBException;
import org.jkiss.dbeaver.ext.adbc.arrow.AdbcObjects;
import org.jkiss.dbeaver.model.exec.DBCException;
import org.jkiss.dbeaver.model.meta.Association;
import org.jkiss.dbeaver.model.meta.Property;
import org.jkiss.dbeaver.model.runtime.DBRProgressMonitor;
import org.jkiss.dbeaver.model.struct.DBSEntity;
import org.jkiss.dbeaver.model.struct.DBSEntityAssociation;
import org.jkiss.dbeaver.model.struct.DBSEntityConstraint;
import org.jkiss.dbeaver.model.struct.DBSEntityType;
import org.jkiss.utils.CommonUtils;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

public class AdbcTable implements DBSEntity {

    private final AdbcSchema schema;
    private final String name;
    private final String tableType;
    private volatile List<AdbcTableColumn> columns;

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
            return getDataSource().callExclusively(monitor, null, adbc -> {
                // Another thread may have read them while this one waited
                List<AdbcTableColumn> result = columns;
                if (result == null) {
                    String catalogName = schema.getParentObject().getName();
                    Schema arrowSchema = adbc.getTableSchema(
                        catalogName.isEmpty() ? null : catalogName,
                        schema.getName().isEmpty() ? null : schema.getName(),
                        name);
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

    @Nullable
    @Override
    public AdbcTableColumn getAttribute(@NotNull DBRProgressMonitor monitor, @NotNull String attributeName) throws DBException {
        return AdbcCatalog.findByName(getAttributes(monitor), attributeName);
    }

    @Nullable
    @Override
    public Collection<? extends DBSEntityConstraint> getConstraints(@NotNull DBRProgressMonitor monitor) {
        return Collections.emptyList();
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
}
