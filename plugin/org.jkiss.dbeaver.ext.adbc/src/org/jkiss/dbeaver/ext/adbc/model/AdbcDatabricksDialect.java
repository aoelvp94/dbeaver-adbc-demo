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
import org.jkiss.dbeaver.model.sql.SQLConstants;
import org.jkiss.utils.ArrayUtils;
import org.jkiss.utils.CommonUtils;

/** What differs in Databricks, Spark and BigQuery: names in backticks, and strings in single or double quotes with backslash escapes. */
public class AdbcDatabricksDialect extends AdbcDialect {

    private static final String[][] IDENTIFIER_QUOTES = {{"`", "`"}};
    private static final String[][] STRING_QUOTES = {{"'", "'"}, {"\"", "\""}};
    private static final String[] EXECUTE_KEYWORDS = {"CALL"};
    private static final String[] NON_TRANSACTION_KEYWORDS = ArrayUtils.concatArrays(
        NON_TRANSACTIONAL_KEYWORDS, new String[]{SQLConstants.KEYWORD_EXPLAIN, "DESCRIBE", "DESC"});

    private final String name;

    AdbcDatabricksDialect(@NotNull String name) {
        this.name = name;
    }

    @NotNull
    @Override
    public String getDialectName() {
        return name;
    }

    @Nullable
    @Override
    public String[][] getIdentifierQuoteStrings() {
        return IDENTIFIER_QUOTES;
    }

    @NotNull
    @Override
    protected String quoteIdentifier(@NotNull String str, @NotNull String[][] quoteStrings) {
        return "`" + str.replace("`", "``") + "`";
    }

    @NotNull
    @Override
    public String[][] getStringQuoteStrings() {
        return STRING_QUOTES;
    }

    /** Not {@code ''}: Databricks may read {@code 'it''s'} as two strings and join them to {@code its}. */
    @NotNull
    @Override
    public String escapeString(@NotNull String string) {
        return string.replace("\\", "\\\\").replace("'", "\\'");
    }

    @NotNull
    @Override
    public String unEscapeString(@Nullable String string) {
        return CommonUtils.notEmpty(string).replaceAll("\\\\(.)", "$1");
    }

    @Override
    public boolean isEscapeBackslash() {
        return true;
    }

    @Override
    public char getStringEscapeCharacter() {
        return '\\';
    }

    @NotNull
    @Override
    public String[] getExecuteKeywords() {
        return EXECUTE_KEYWORDS;
    }

    @NotNull
    @Override
    public String[] getNonTransactionKeywords() {
        return NON_TRANSACTION_KEYWORDS;
    }

    @Nullable
    @Override
    public String[][] getBlockBoundStrings() {
        return null;
    }
}
