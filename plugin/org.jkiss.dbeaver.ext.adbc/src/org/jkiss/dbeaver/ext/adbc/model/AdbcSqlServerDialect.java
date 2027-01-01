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
import org.jkiss.dbeaver.model.DBPDataKind;
import org.jkiss.dbeaver.model.struct.DBSTypedObject;

import java.util.regex.Pattern;

public class AdbcSqlServerDialect extends AdbcDialect {

    private static final String[][] IDENTIFIER_QUOTES = {{"[", "]"}, {"\"", "\""}};
    private static final String[] SCRIPT_DELIMITERS = {";", "GO"};
    private static final String[] EXECUTE_KEYWORDS = {"EXEC", "EXECUTE"};
    private static final Pattern NOT_ASCII = Pattern.compile("[^\\x00-\\x7F]");
    private static final Pattern CONTINUED_LINE = Pattern.compile("\\\\(\\r?\\n)");

    @NotNull
    @Override
    public String getDialectName() {
        return "SQL Server";
    }

    @Nullable
    @Override
    public String[][] getIdentifierQuoteStrings() {
        return IDENTIFIER_QUOTES;
    }

    @NotNull
    @Override
    protected String quoteIdentifier(@NotNull String str, @NotNull String[][] quoteStrings) {
        return "[" + str.replace("]", "]]") + "]";
    }

    @NotNull
    @Override
    public String[] getScriptDelimiters() {
        return SCRIPT_DELIMITERS;
    }

    /** For newer versions of DBeaver; 26.0 does not have it. */
    @NotNull
    public String[] getBatchDelimiters() {
        return new String[]{"GO"};
    }

    /** MERGE needs its semicolon. */
    @Override
    public boolean isDelimiterAfterQuery() {
        return true;
    }

    @NotNull
    @Override
    public String[] getExecuteKeywords() {
        return EXECUTE_KEYWORDS;
    }

    /**
     * Without the N, characters outside the code page of the database become question marks. With it, a filter on a VARCHAR
     * column may not use its index, so only text that needs it has it. SQL Server removes a backslash at the end of a
     * line, together with the line break, so such a text has to be put together.
     */
    @NotNull
    @Override
    public String getQuotedString(@NotNull String string) {
        String prefix = NOT_ASCII.matcher(string).find() ? "N'" : "'";
        String literal = prefix + escapeString(string) + "'";
        if (!CONTINUED_LINE.matcher(string).find()) {
            return literal;
        }
        // Short strings together are cut at 8000 bytes, unless one is of a type without that limit
        return "(CAST('' AS NVARCHAR(MAX)) + " + CONTINUED_LINE.matcher(literal).replaceAll("\\\\' + " + prefix + "$1") + ")";
    }

    @Override
    public boolean isQuotedString(@NotNull String string) {
        return super.isQuotedString(string.startsWith("N'") ? string.substring(1) : string);
    }

    /** SQL Server has no words for true and false. */
    @NotNull
    @Override
    public String escapeScriptValue(DBSTypedObject attribute, @NotNull Object value, @NotNull String strValue) {
        if (value instanceof Boolean || attribute.getDataKind() == DBPDataKind.BOOLEAN) {
            if ("true".equalsIgnoreCase(strValue)) {
                return "1";
            } else if ("false".equalsIgnoreCase(strValue)) {
                return "0";
            }
        }
        return super.escapeScriptValue(attribute, value, strValue);
    }
}
