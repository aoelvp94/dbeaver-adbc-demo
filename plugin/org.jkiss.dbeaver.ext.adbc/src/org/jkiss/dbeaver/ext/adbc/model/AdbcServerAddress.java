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

import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The server in a database URI, for connections through a tunnel.
 */
public record AdbcServerAddress(@NotNull String host, int port) {

    // One server only: a list of them, as PostgreSQL allows, does not match
    private static final Pattern URI = Pattern.compile(
        "(?<start>(?<scheme>[A-Za-z][\\w+.-]*)://(?:[^/?#]*@)?)(?<host>\\[[^\\]/?#]+]|[^\\[\\]:/?#@,]+)(?::(?<port>\\d{1,5}))?(?<rest>(?:[/?#].*)?)",
        Pattern.DOTALL);
    private static final Map<String, Integer> DEFAULT_PORTS = Map.of(
        "postgresql", 5432, "postgres", 5432, "redshift", 5439, "mysql", 3306, "mariadb", 3306, "mssql", 1433, "sqlserver", 1433, "http", 80, "https", 443);

    /** Returns null if the URI has no single server, or no port and the usual one is not known. */
    @Nullable
    public static AdbcServerAddress of(@NotNull String uri) {
        Matcher matcher = URI.matcher(uri);
        if (!matcher.matches()) {
            return null;
        }
        String host = matcher.group("host");
        if (host.startsWith("[")) {
            host = host.substring(1, host.length() - 1);
        }
        String port = matcher.group("port");
        Integer number = port == null ? DEFAULT_PORTS.get(matcher.group("scheme").toLowerCase(Locale.ROOT)) : Integer.valueOf(port);
        return number == null ? null : new AdbcServerAddress(host, number);
    }

    /** The URI with this server instead of its own. The URI must have one. */
    @NotNull
    public String replaceIn(@NotNull String uri) {
        Matcher matcher = URI.matcher(uri);
        if (!matcher.matches()) {
            throw new IllegalArgumentException("No server in the database URI");
        }
        return matcher.group("start") + (host.indexOf(':') < 0 ? host : "[" + host + "]") + ":" + port + matcher.group("rest");
    }
}
