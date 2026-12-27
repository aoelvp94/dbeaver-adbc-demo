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
import org.jkiss.dbeaver.ext.adbc.arrow.AdbcObjects;
import org.jkiss.dbeaver.model.exec.DBCException;
import org.jkiss.dbeaver.model.meta.Association;
import org.jkiss.dbeaver.model.meta.Property;
import org.jkiss.dbeaver.model.runtime.DBRProgressMonitor;
import org.jkiss.dbeaver.model.struct.DBSObject;
import org.jkiss.dbeaver.model.struct.rdb.DBSSchema;
import org.jkiss.utils.CommonUtils;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

public class AdbcSchema implements DBSSchema {

    private final AdbcCatalog catalog;
    private final String name;
    // Null until they are read
    private volatile List<AdbcTable> tables;

    AdbcSchema(@NotNull AdbcCatalog catalog, @NotNull AdbcObjects.SchemaInfo info) {
        this.catalog = catalog;
        this.name = CommonUtils.notEmpty(info.name());
        if (info.tables() != null) {
            this.tables = createTables(info.tables());
        }
    }

    @NotNull
    private List<AdbcTable> createTables(@NotNull List<AdbcObjects.TableInfo> infos) {
        List<AdbcTable> result = new ArrayList<>();
        for (AdbcObjects.TableInfo tableInfo : infos) {
            result.add(new AdbcTable(this, tableInfo));
        }
        return result;
    }

    @NotNull
    @Override
    @Property(viewable = true, order = 1)
    public String getName() {
        return name;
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
    public AdbcCatalog getParentObject() {
        return catalog;
    }

    @NotNull
    @Override
    public AdbcDataSource getDataSource() {
        return catalog.getDataSource();
    }

    @Association
    public List<AdbcTable> getTables(@NotNull DBRProgressMonitor monitor) throws DBException {
        List<AdbcTable> cached = tables;
        if (cached != null) {
            return cached;
        }
        try {
            return getDataSource().callExclusively(monitor, adbc -> {
                // Another thread may have read them while this one waited
                if (tables == null) {
                    tables = createTables(AdbcObjects.readTables(adbc, catalog.getName(), name));
                }
                return tables;
            });
        } catch (DBException e) {
            throw e;
        } catch (Exception e) {
            throw new DBCException("Error reading the tables of schema '" + name + "'", e);
        }
    }

    @Override
    public Collection<? extends DBSObject> getChildren(@NotNull DBRProgressMonitor monitor) throws DBException {
        return getTables(monitor);
    }

    @Override
    public DBSObject getChild(@NotNull DBRProgressMonitor monitor, @NotNull String childName) throws DBException {
        return AdbcCatalog.findByName(getTables(monitor), childName);
    }

    @NotNull
    @Override
    public Class<? extends DBSObject> getPrimaryChildType(@Nullable DBRProgressMonitor monitor) {
        return AdbcTable.class;
    }

    @Override
    public void cacheStructure(@NotNull DBRProgressMonitor monitor, int scope) {
    }

    /** The navigator shows this for a schema without a name, as in MySQL and SQLite. */
    @Override
    public String toString() {
        return name.isEmpty() ? "Tables" : name;
    }
}
