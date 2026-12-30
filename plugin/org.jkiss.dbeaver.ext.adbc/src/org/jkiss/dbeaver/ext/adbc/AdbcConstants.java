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

import java.util.Set;

public final class AdbcConstants {

    public static final String PARAM_DRIVER = "adbc.driver";
    public static final String PARAM_ENTRYPOINT = "adbc.entrypoint";
    public static final String PARAM_DATABASE_OPTION = "adbc.database-option";
    /** What the connection form says about the user name and password. */
    public static final String PARAM_LOGIN_HINT = "adbc.login-hint";

    /** The settings of the plugin itself. Everything else goes to the driver, whose options may also start with "adbc.". */
    public static final Set<String> PARAMS = Set.of(PARAM_DRIVER, PARAM_ENTRYPOINT, PARAM_DATABASE_OPTION, PARAM_LOGIN_HINT);

    public static final String DEFAULT_DATABASE_OPTION = "uri";

    private AdbcConstants() {
    }
}
