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
package org.jkiss.dbeaver.ext.adbc;

import org.jkiss.code.NotNull;
import org.jkiss.code.Nullable;
import org.jkiss.dbeaver.DBException;
import org.jkiss.dbeaver.ext.adbc.model.AdbcDataSource;
import org.jkiss.dbeaver.ext.adbc.model.AdbcServerAddress;
import org.jkiss.dbeaver.model.DBPDataSourceContainer;
import org.jkiss.dbeaver.model.DBPDataSourceProvider;
import org.jkiss.dbeaver.model.app.DBPPlatform;
import org.jkiss.dbeaver.model.connection.DBPConnectionConfiguration;
import org.jkiss.dbeaver.model.connection.DBPDriver;
import org.jkiss.dbeaver.model.net.DBWHandlerConfiguration;
import org.jkiss.dbeaver.model.net.DBWHandlerConfigurator;
import org.jkiss.dbeaver.model.net.DBWNetworkHandler;
import org.jkiss.dbeaver.model.preferences.DBPPropertyDescriptor;
import org.jkiss.dbeaver.model.runtime.DBRProgressMonitor;
import org.jkiss.utils.CommonUtils;

/**
 * Does not extend AbstractDataSourceProvider, which DBeaver 26.0 does not have, so that one build works in both.
 */
public class AdbcDataSourceProvider implements DBPDataSourceProvider<AdbcDataSource>, DBWHandlerConfigurator {

    @Override
    public void init(@NotNull DBPPlatform platform) {
        // nothing to prepare
    }

    @NotNull
    @Override
    public Class<AdbcDataSource> getDataSourceClass() {
        return AdbcDataSource.class;
    }

    @NotNull
    @Override
    public DBPPropertyDescriptor[] getConnectionProperties(
        @NotNull DBRProgressMonitor monitor,
        @NotNull DBPDriver driver,
        @Nullable DBPDataSourceContainer dataSourceContainer,
        @NotNull DBPConnectionConfiguration connectionInfo
    ) {
        return new DBPPropertyDescriptor[0];
    }

    /** The same method as DBeaver 26.0 declares it. */
    @NotNull
    public DBPPropertyDescriptor[] getConnectionProperties(
        @NotNull DBRProgressMonitor monitor,
        @NotNull DBPDriver driver,
        @NotNull DBPConnectionConfiguration connectionInfo
    ) {
        return new DBPPropertyDescriptor[0];
    }

    @Override
    public long getFeatures() {
        return FEATURE_CATALOGS | FEATURE_SCHEMAS;
    }

    @NotNull
    @Override
    public String getConnectionURL(@NotNull DBPDriver driver, @NotNull DBPConnectionConfiguration connectionInfo) {
        return "adbc:" + AdbcDataSource.resolveParameter(driver, connectionInfo, AdbcConstants.PARAM_DRIVER) +
            ":" + connectionInfo.getDatabaseName();
    }

    /** Tells a tunnel where to go. The connection has the server only in its URI. */
    @Override
    public void activateHandler(
        @NotNull DBWNetworkHandler handler,
        @NotNull DBPConnectionConfiguration connectionInfo,
        @NotNull DBWHandlerConfiguration configuration
    ) {
        AdbcServerAddress server = AdbcServerAddress.of(CommonUtils.notEmpty(connectionInfo.getDatabaseName()));
        if (server == null) {
            throw new IllegalArgumentException("A tunnel needs a database URI with one server and its port, as in mysql://host:3306/database");
        }
        connectionInfo.setHostName(server.host());
        connectionInfo.setHostPort(Integer.toString(server.port()));
    }

    @NotNull
    @Override
    public AdbcDataSource openDataSource(
        @NotNull DBRProgressMonitor monitor,
        @NotNull DBPDataSourceContainer container
    ) throws DBException {
        return new AdbcDataSource(container);
    }
}
