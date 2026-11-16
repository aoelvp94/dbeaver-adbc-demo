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
import org.jkiss.dbeaver.ext.adbc.arrow.AdbcObjects;
import org.jkiss.dbeaver.model.DBPNamedObject;
import org.jkiss.dbeaver.model.meta.Association;
import org.jkiss.dbeaver.model.meta.Property;
import org.jkiss.dbeaver.model.runtime.DBRProgressMonitor;
import org.jkiss.dbeaver.model.struct.DBSObject;
import org.jkiss.dbeaver.model.struct.rdb.DBSCatalog;
import org.jkiss.utils.CommonUtils;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

public class AdbcCatalog implements DBSCatalog {

    private final AdbcDataSource dataSource;
    private final String name;
    private final List<AdbcSchema> schemas = new ArrayList<>();

    AdbcCatalog(@NotNull AdbcDataSource dataSource, @NotNull AdbcObjects.CatalogInfo info) {
        this.dataSource = dataSource;
        this.name = CommonUtils.notEmpty(info.name());
        for (AdbcObjects.SchemaInfo schemaInfo : info.schemas()) {
            schemas.add(new AdbcSchema(this, schemaInfo));
        }
    }

    @Nullable
    static <T extends DBPNamedObject> T findByName(@NotNull Collection<T> objects, @NotNull String name) {
        for (T object : objects) {
            if (object.getName().equals(name)) {
                return object;
            }
        }
        return null;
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
    public AdbcDataSource getParentObject() {
        return dataSource;
    }

    @NotNull
    @Override
    public AdbcDataSource getDataSource() {
        return dataSource;
    }

    @Association
    public List<AdbcSchema> getSchemas(@NotNull DBRProgressMonitor monitor) {
        return schemas;
    }

    @Override
    public Collection<? extends DBSObject> getChildren(@NotNull DBRProgressMonitor monitor) {
        return schemas;
    }

    @Override
    public DBSObject getChild(@NotNull DBRProgressMonitor monitor, @NotNull String childName) {
        return findByName(schemas, childName);
    }

    @NotNull
    @Override
    public Class<? extends DBSObject> getPrimaryChildType(@Nullable DBRProgressMonitor monitor) {
        return AdbcSchema.class;
    }

    @Override
    public void cacheStructure(@NotNull DBRProgressMonitor monitor, int scope) {
    }
}
