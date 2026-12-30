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
import org.jkiss.dbeaver.model.DBPDataKind;
import org.jkiss.dbeaver.model.impl.sql.BasicSQLDialect;
import org.jkiss.dbeaver.model.struct.DBSTypedObject;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.temporal.Temporal;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public class AdbcDialect extends BasicSQLDialect {

    private static final Pattern LITERAL = Pattern.compile(
        "[+-]?(?:\\d+\\.?\\d*|\\.\\d+)(?:e[+-]?\\d+)?|true|false", Pattern.CASE_INSENSITIVE);

    // Java leaves out seconds that are zero, and BigQuery does not read such a time
    private static final Pattern NO_SECONDS = Pattern.compile("((?:.*T)?\\d\\d:\\d\\d)(Z|[+-]\\d\\d:\\d\\d.*)?");

    @NotNull
    @Override
    public String getDialectName() {
        return "ADBC";
    }

    /** Databases differ in how they fold the case of unquoted names. */
    @Override
    public boolean isQuoteIdentifiersAlways() {
        return true;
    }

    /** True if the database reads a long number as a double, which loses digits, but a string as the type of the column. */
    protected boolean isLongNumberQuoted() {
        return false;
    }

    /** Dates, times and other values that are not numbers or booleans need quotes in a filter. */
    @NotNull
    @Override
    public String escapeScriptValue(DBSTypedObject attribute, @NotNull Object value, @NotNull String strValue) {
        if ("money".equals(attribute.getTypeName())) {
            return getQuotedString(strValue); // PostgreSQL does not compare it with a number
        }
        if (isLongNumberQuoted() && (value instanceof BigDecimal || value instanceof BigInteger)) {
            return getQuotedString(strValue);
        }
        if (value instanceof Boolean || value instanceof Number && !strValue.contains("N") && !strValue.contains("Inf")
            || attribute.getDataKind() == DBPDataKind.BINARY || isQuotedString(strValue)) {
            return strValue;
        }
        if (value instanceof CharSequence && attribute.getDataKind() != DBPDataKind.DATETIME
            && LITERAL.matcher(strValue).matches()) {
            return strValue; // typed in by the user for a number or boolean column
        }
        if (value instanceof Temporal) {
            Matcher time = NO_SECONDS.matcher(strValue);
            if (time.matches()) {
                return getQuotedString(time.group(1) + ":00" + (time.group(2) == null ? "" : time.group(2)));
            }
        }
        return getQuotedString(strValue);
    }
}
