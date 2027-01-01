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
package org.jkiss.dbeaver.ext.adbc.arrow;

import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * A SQL Server query whose decimals come as the bytes that the server keeps them in. The driver needs about three times as
 * long for a DECIMAL or MONEY value as for those bytes. {@code EXEC ... WITH RESULT SETS} has the server convert them,
 * without changes to the query itself.
 *
 * @param sql the statement to run
 * @param decimals for each column, its type, or null if the column stays as it is
 */
public record SqlServerQuery(String sql, List<Decimal> decimals) {

    /** Lists the columns of the query in the string literal %s. */
    static final String DESCRIBE = "SELECT ISNULL(name, ''), ISNULL(system_type_name, ''), ISNULL(collation_name, ''), CAST(is_nullable AS VARCHAR(1)), CAST(precision AS VARCHAR(3)), "
        + "CAST(scale AS VARCHAR(3)) FROM sys.dm_exec_describe_first_result_set(%s, NULL, 0) ORDER BY column_ordinal";

    private static final Pattern DECIMAL_TYPE = Pattern.compile("(?:decimal|numeric)\\(.*|money|smallmoney");
    private static final Pattern OTHER_TYPE = Pattern.compile(
        "(?:bigint|int|smallint|tinyint|bit|float|real|date|time|datetime|datetime2|smalldatetime|datetimeoffset|char|varchar|nchar|nvarchar"
            + "|binary|varbinary|uniqueidentifier)(?:\\(.*)?");

    private static final Pattern TEXT_OR_COMMENT = Pattern.compile(
        "'(?:[^']|'')*+'|\"(?:[^\"]|\"\")*+\"|\\[(?:[^]]|]])*+]|--[^\\n]*|/\\*(?:[^*]|\\*(?!/))*+\\*/");
    private static final Pattern PARENTHESES = Pattern.compile("\\([^()]*\\)");
    private static final Pattern NEXT_SELECT = Pattern.compile("\\b(?:UNION(?:\\s+ALL)?|EXCEPT|INTERSECT)\\s+SELECT\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern SELECT = Pattern.compile("\\bSELECT\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern OTHER_STATEMENT = Pattern.compile(
        ";|/\\*|\\*/|\\b(?:INTO|INSERT|UPDATE|DELETE|MERGE|EXEC|EXECUTE|SET|USE|DECLARE|CREATE|ALTER|DROP|TRUNCATE|IF|WHILE|BEGIN|COMMIT|ROLLBACK|PRINT"
            + "|WAITFOR|DBCC|GRANT|REVOKE|FOR)\\b", Pattern.CASE_INSENSITIVE);
    // SQL Server removes them from a string
    private static final Pattern CONTINUED_LINE = Pattern.compile("\\\\\\r?\\n");

    /** The type of a column that comes as bytes. */
    public record Decimal(String typeName, int precision, int scale) {
    }

    /** True for a single query. May be false for some of them, which then run as they are. */
    static boolean isSupported(String query) {
        if (CONTINUED_LINE.matcher(query).find()) {
            return false;
        }
        String outer = TEXT_OR_COMMENT.matcher(query).replaceAll(" x ").strip().replaceFirst(";+\\z", "");
        for (String inner = null; !outer.equals(inner); ) {
            inner = outer;
            if (OTHER_STATEMENT.matcher(inner).find()) {
                return false;
            }
            outer = PARENTHESES.matcher(inner).replaceAll(" x ");
        }
        return SELECT.matcher(NEXT_SELECT.matcher(outer).replaceAll(" ")).results().count() == 1;
    }

    static String literal(String query) {
        return "N'" + query.replace("'", "''") + "'";
    }

    /** @param columns the result of {@link #DESCRIBE}. Returns null if the query has no decimals or has to run as it is. */
    static SqlServerQuery of(String query, List<List<String>> columns) {
        List<Decimal> decimals = new ArrayList<>();
        StringBuilder types = new StringBuilder();
        for (List<String> column : columns) {
            String name = column.get(0);
            String type = column.get(1);
            if (name.isEmpty() || type.isEmpty()) { // for example, a type made with .NET
                return null;
            }
            boolean decimal = DECIMAL_TYPE.matcher(type).matches();
            if (!decimal && !OTHER_TYPE.matcher(type).matches()) {
                return null;
            }
            decimals.add(decimal ? new Decimal(type.replace("numeric", "decimal").toUpperCase(Locale.ENGLISH),
                Integer.parseInt(column.get(4)), Integer.parseInt(column.get(5))) : null);
            types.append(types.isEmpty() ? "" : ", ").append('[').append(name.replace("]", "]]")).append("] ")
                .append(!decimal ? type : type.equals("money") ? "varbinary(8)" : type.equals("smallmoney") ? "varbinary(4)" : "varbinary(20)")
                // Without it, text would be converted to the code page of the database
                .append(decimal || column.get(2).isEmpty() ? "" : " COLLATE " + column.get(2))
                .append("0".equals(column.get(3)) ? " NOT NULL" : " NULL");
        }
        return decimals.stream().allMatch(d -> d == null) ? null
            : new SqlServerQuery("EXEC (" + literal(query) + ") WITH RESULT SETS ((" + types + "))", decimals);
    }

    /** The columns as the query itself has them. {@link SqlServerTypes#converter} makes numbers of their bytes. */
    public List<Field> describe(List<Field> fields) {
        List<Field> result = new ArrayList<>();
        for (int i = 0; i < fields.size(); i++) {
            Field field = fields.get(i);
            Decimal decimal = decimals.get(i);
            if (decimal != null) {
                Map<String, String> metadata = new HashMap<>(field.getMetadata());
                metadata.put(SqlServerTypes.TYPE, decimal.typeName);
                metadata.put(SqlServerTypes.BYTES, "true");
                field = new Field(field.getName(), new FieldType(
                    field.isNullable(), new ArrowType.Decimal(decimal.precision, decimal.scale, 128), null, metadata), null);
            }
            result.add(field);
        }
        return result;
    }
}
