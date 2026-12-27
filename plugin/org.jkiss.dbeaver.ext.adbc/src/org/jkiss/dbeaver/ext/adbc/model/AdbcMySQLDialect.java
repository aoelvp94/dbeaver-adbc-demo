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

/** What differs in MySQL: names in backticks, backslashes in strings, and # comments. */
public class AdbcMySQLDialect extends AdbcDialect {

    // Double quotes are names only if the server's sql_mode has ANSI_QUOTES
    private static final String[][] IDENTIFIER_QUOTES = {{"`", "`"}, {"\"", "\""}};
    private static final String[] LINE_COMMENTS = {"-- ", "--\t", "#"};
    private static final String[] EXECUTE_KEYWORDS = {"CALL"};
    private static final String[] NON_TRANSACTION_KEYWORDS = ArrayUtils.concatArrays(
        NON_TRANSACTIONAL_KEYWORDS, new String[]{SQLConstants.KEYWORD_EXPLAIN, "DESCRIBE", "DESC"});

    @NotNull
    @Override
    public String getDialectName() {
        return "MySQL";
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

    @Override
    public boolean isEscapeBackslash() {
        return true;
    }

    @Override
    public char getStringEscapeCharacter() {
        return '\\';
    }

    @Override
    public String[] getSingleLineComments() {
        return LINE_COMMENTS;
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
    public String getScriptDelimiterRedefiner() {
        return "DELIMITER";
    }

    @Nullable
    @Override
    public String[][] getBlockBoundStrings() {
        return null; // no anonymous blocks
    }
}
