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
import org.jkiss.dbeaver.model.struct.DBSTypedObject;

/** Trino does not compare dates, times and UUIDs with strings. The literals need their type. */
public class AdbcTrinoDialect extends AdbcDialect {

    @NotNull
    @Override
    public String getDialectName() {
        return "Trino";
    }

    @NotNull
    @Override
    public String getTypeCastClause(@NotNull DBSTypedObject attribute, @NotNull String expression, boolean isInCondition) {
        if (!isQuotedString(expression)) {
            return expression;
        } else if ("UUID".equals(attribute.getTypeName())) {
            return "UUID " + expression;
        } else if (attribute.getDataKind() != DBPDataKind.DATETIME) {
            return expression;
        }
        // Java writes 2024-02-29T13:45:30+09:00, Trino reads 2024-02-29 13:45:30 +09:00
        String value = expression.replaceFirst("(\\d)T(\\d)", "$1 $2").replaceFirst("(\\d:[\\d:.]*)(Z|[+-]\\d\\d:\\d\\d)'$", "$1 $2'");
        return attribute.getTypeName().replaceFirst(" .*", "") + " " + value;
    }
}
