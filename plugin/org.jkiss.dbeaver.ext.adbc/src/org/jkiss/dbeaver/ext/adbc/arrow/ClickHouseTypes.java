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

import java.math.BigInteger;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.sql.Types;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * ClickHouse types that arrive as plain numbers or bytes: DateTime, Enum, IPv4, IPv6 and the 128 and 256-bit integers.
 * Arrow does not tell them apart from real numbers, so {@link #addTypes} puts the name of the type, which the server
 * gives, into the column's metadata.
 */
public final class ClickHouseTypes {

    private static final String TYPE = "clickhouse.type";
    private static final String ZONE = "clickhouse.zone";
    private static final Pattern WRAPPED = Pattern.compile("(?:Nullable|LowCardinality)\\((.*)\\)", Pattern.DOTALL);
    private static final Pattern ARRAY = Pattern.compile("Array\\((.*)\\)", Pattern.DOTALL);
    private static final Pattern DATE_TIME = Pattern.compile("DateTime(?:\\('([^']+)'\\))?");
    private static final Pattern BIG_INTEGER = Pattern.compile("(U?)Int(?:128|256)");
    private static final Pattern ENUM_VALUE = Pattern.compile("'((?:[^'\\\\]|\\\\.)*)' = (-?\\d+)", Pattern.DOTALL);

    private ClickHouseTypes() {
    }

    /** True if the Arrow type can stand for one of these ClickHouse types. */
    static boolean isAmbiguous(Field field) {
        ArrowType type = field.getType();
        if (type instanceof ArrowType.Int integer) {
            return integer.getIsSigned() ? integer.getBitWidth() <= 16 : integer.getBitWidth() == 32;
        } else if (type instanceof ArrowType.FixedSizeBinary bytes) {
            return bytes.getByteWidth() == 16 || bytes.getByteWidth() == 32;
        }
        return type instanceof ArrowType.List && field.getChildren().stream().anyMatch(ClickHouseTypes::isAmbiguous);
    }

    /**
     * @param columns name and type of each column
     * @param zone time zone of DateTime columns that have none
     */
    static List<Field> addTypes(List<Field> fields, List<List<String>> columns, ZoneId zone) {
        if (columns.size() != fields.size()) {
            return fields;
        }
        List<Field> result = new ArrayList<>();
        for (int i = 0; i < fields.size(); i++) {
            Field field = fields.get(i);
            Map<String, String> metadata = new HashMap<>(field.getMetadata());
            metadata.put(TYPE, columns.get(i).get(1));
            metadata.put(ZONE, zone.getId());
            result.add(new Field(
                field.getName(),
                new FieldType(field.isNullable(), field.getType(), field.getDictionary(), metadata),
                field.getChildren()));
        }
        return result;
    }

    /** Converts the values of a column, except NULL, to what the ClickHouse type stands for. Null if there is nothing to convert. */
    public static UnaryOperator<Object> converter(Field field) {
        String type = field.getMetadata().get(TYPE);
        return type == null ? null : converter(type, field.getMetadata().get(ZONE));
    }

    private static UnaryOperator<Object> converter(String fullType, String serverZone) {
        String type = unwrap(fullType);
        Matcher array = ARRAY.matcher(type);
        if (array.matches()) {
            UnaryOperator<Object> element = converter(array.group(1), serverZone);
            return element == null ? null : list -> {
                List<Object> result = new ArrayList<>();
                for (Object value : (List<?>) list) {
                    result.add(value == null ? null : element.apply(value));
                }
                return result;
            };
        }
        Matcher dateTime = DATE_TIME.matcher(type);
        if (dateTime.matches()) {
            ZoneId zone = ZoneId.of(dateTime.group(1) == null ? serverZone : dateTime.group(1));
            return value -> OffsetDateTime.ofInstant(Instant.ofEpochSecond(((Number) value).longValue()), zone);
        }
        Matcher bigInteger = BIG_INTEGER.matcher(type);
        if (bigInteger.matches()) {
            boolean unsigned = !bigInteger.group(1).isEmpty();
            return value -> {
                byte[] bytes = reverse((byte[]) value);
                return unsigned ? new BigInteger(1, bytes) : new BigInteger(bytes);
            };
        }
        if (type.equals("IPv4")) {
            return value -> {
                long address = ((Number) value).longValue();
                return (address >> 24 & 255) + "." + (address >> 16 & 255) + "." + (address >> 8 & 255) + "." + (address & 255);
            };
        } else if (type.equals("IPv6")) {
            return value -> {
                try {
                    return InetAddress.getByAddress((byte[]) value).getHostAddress();
                } catch (UnknownHostException e) {
                    throw new IllegalArgumentException(e);
                }
            };
        } else if (isEnum(type)) {
            Map<Integer, String> names = new HashMap<>();
            Matcher matcher = ENUM_VALUE.matcher(type);
            while (matcher.find()) {
                names.put(Integer.valueOf(matcher.group(2)), matcher.group(1).replaceAll("(?s)\\\\(.)", "$1"));
            }
            return value -> names.getOrDefault(((Number) value).intValue(), value.toString());
        }
        return null;
    }

    /** Null if the Arrow type says it. */
    static ArrowColumnType columnType(Field field) {
        String type = field.getMetadata().get(TYPE);
        if (type == null) {
            return null;
        }
        type = unwrap(type);
        if (DATE_TIME.matcher(type).matches()) {
            return ArrowValues.simple("TIMESTAMP WITH TIME ZONE", Types.TIMESTAMP_WITH_TIMEZONE, "DATETIME");
        } else if (BIG_INTEGER.matcher(type).matches()) {
            return ArrowValues.simple(type.toUpperCase(Locale.ROOT), Types.DECIMAL, "NUMERIC");
        } else if (type.startsWith("IPv")) {
            return ArrowValues.simple(type, Types.OTHER, "STRING");
        } else if (isEnum(type)) {
            return ArrowValues.simple("ENUM", Types.VARCHAR, "STRING");
        }
        return null;
    }

    private static boolean isEnum(String type) {
        return type.startsWith("Enum8(") || type.startsWith("Enum16(");
    }

    private static String unwrap(String type) {
        Matcher matcher = WRAPPED.matcher(type);
        return matcher.matches() ? unwrap(matcher.group(1)) : type;
    }

    private static byte[] reverse(byte[] bytes) {
        byte[] result = new byte[bytes.length];
        for (int i = 0; i < bytes.length; i++) {
            result[i] = bytes[bytes.length - 1 - i];
        }
        return result;
    }
}
