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
import org.jkiss.dbeaver.model.DBPTransactionIsolation;
import org.jkiss.dbeaver.model.impl.AbstractDataSourceInfo;
import org.jkiss.utils.CommonUtils;
import org.osgi.framework.Version;

import java.util.Collection;

public class AdbcDataSourceInfo extends AbstractDataSourceInfo {

    private final String driverName;
    private final String productName;
    private final String productVersion;
    private final boolean editable;

    /** The product name and version are null if the driver does not know them. */
    public AdbcDataSourceInfo(@NotNull String driverName, @Nullable String productName, @Nullable String productVersion, boolean editable) {
        this.driverName = driverName;
        this.productName = productName;
        this.productVersion = productVersion;
        this.editable = editable;
    }

    @Override
    public boolean isReadOnlyData() {
        return false;
    }

    /** The plugin does not change tables, only their rows. But if this is true, the table editor does not save rows either. */
    @Override
    public boolean isReadOnlyMetaData() {
        return !editable;
    }

    @Override
    public String getDatabaseProductName() {
        return CommonUtils.toString(productName, "ADBC");
    }

    @Override
    public String getDatabaseProductVersion() {
        return CommonUtils.toString(productVersion, "?");
    }

    @Override
    public Version getDatabaseVersion() {
        return new Version(1, 0, 0);
    }

    @Override
    public String getDriverName() {
        return driverName;
    }

    @Override
    public String getDriverVersion() {
        return "1.0";
    }

    @Override
    public String getSchemaTerm() {
        return "Schema";
    }

    @Override
    public String getProcedureTerm() {
        return "Procedure";
    }

    @Override
    public String getCatalogTerm() {
        return "Catalog";
    }

    @Override
    public boolean supportsTransactions() {
        return false;
    }

    @Override
    public boolean supportsSavepoints() {
        return false;
    }

    @Override
    public boolean supportsReferentialIntegrity() {
        return false;
    }

    @Override
    public boolean supportsIndexes() {
        return false;
    }

    @Override
    public boolean supportsStoredCode() {
        return false;
    }

    @Override
    public Collection<DBPTransactionIsolation> getSupportedTransactionsIsolation() {
        return null;
    }

    @Override
    public boolean supportsBatchUpdates() {
        return false;
    }

    /** The only constraints are primary keys. Not all drivers say that their columns are not nullable. */
    @Override
    public boolean supportsNullableUniqueConstraints() {
        return true;
    }

    @Override
    public boolean supportsResultSetLimit() {
        return true;
    }

}
