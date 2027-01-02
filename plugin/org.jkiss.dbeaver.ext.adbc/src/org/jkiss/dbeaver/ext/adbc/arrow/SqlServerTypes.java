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

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HexFormat;
import java.util.Set;
import java.util.UUID;
import java.util.function.UnaryOperator;

/** SQL Server types. The driver puts their names in the metadata of the columns. */
public final class SqlServerTypes {

    static final String TYPE = "MSSQL:type";
    /** In the metadata of a decimal that comes as bytes, see {@link SqlServerQuery}. */
    static final String BYTES = "dbeaver.bytes";

    private static final Set<String> LOCAL_TIMES = Set.of("DATETIME", "DATETIME2", "SMALLDATETIME");

    private static final VarHandle INT_LITTLE = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle LONG_LITTLE = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.LITTLE_ENDIAN);
    private static final VarHandle INT_BIG = MethodHandles.byteArrayViewVarHandle(int[].class, ByteOrder.BIG_ENDIAN);
    private static final VarHandle LONG_BIG = MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.BIG_ENDIAN);

    private SqlServerTypes() {
    }

    /** The type as SQL Server names it, or null for other databases. */
    private static String typeName(Field field) {
        return field.getMetadata() == null ? null : field.getMetadata().get(TYPE);
    }

    /** True for dates with a time that have no time zone. The driver says that they are in UTC. */
    static boolean isLocalTime(Field field) {
        String type = typeName(field);
        return type != null && LOCAL_TIMES.contains(type);
    }

    /** Converts the values of a column that {@link SqlServerQuery} has changed. Null for others. */
    public static UnaryOperator<Object> converter(Field field) {
        if (field.getMetadata() == null || !field.getMetadata().containsKey(BYTES)) {
            return null;
        }
        return typeName(field).endsWith("MONEY") ? value -> money((byte[]) value) : value -> decimal((byte[]) value);
    }

    /** A number of 1/10000, the highest byte first. */
    private static BigDecimal money(byte[] bytes) {
        return BigDecimal.valueOf(bytes.length == 4 ? (int) INT_BIG.get(bytes, 0) : (long) LONG_BIG.get(bytes, 0), 4);
    }

    /** The precision, the scale, a 0, 1 if the number is not negative, and the digits as a number, the lowest byte first. */
    static BigDecimal decimal(byte[] bytes) {
        int scale = bytes[1];
        boolean negative = bytes[3] == 0;
        if (bytes.length == 8 || bytes.length == 12 && (long) LONG_LITTLE.get(bytes, 4) >= 0) {
            long value = bytes.length == 8 ? (int) INT_LITTLE.get(bytes, 4) & 0xFFFFFFFFL : (long) LONG_LITTLE.get(bytes, 4);
            return BigDecimal.valueOf(negative ? -value : value, scale);
        }
        byte[] digits = new byte[bytes.length - 4];
        for (int i = 0; i < digits.length; i++) {
            digits[i] = bytes[bytes.length - 1 - i];
        }
        return new BigDecimal(new BigInteger(negative ? -1 : 1, digits), scale);
    }

    static boolean isVariant(Field field) {
        return field.getType() instanceof ArrowType.Struct && "SQL_VARIANT".equals(typeName(field));
    }

    /** Null for other databases. */
    static ArrowColumnType columnType(Field field, ArrowColumnType arrowType) {
        String type = typeName(field);
        if (type == null) {
            return null;
        } else if (isLocalTime(field)) {
            return ArrowValues.simple(type, Types.TIMESTAMP, "DATETIME");
        } else if (isVariant(field)) {
            return ArrowValues.simple(type, Types.OTHER, "STRING");
        }
        return new ArrowColumnType(
            type, arrowType.sqlType(), arrowType.dataKind(), arrowType.precision(), arrowType.scale(), arrowType.maxLength());
    }

    /**
     * The text of a value in the Parquet format for variants, which the driver uses for SQL_VARIANT. That type has only
     * single values, so there are no objects or lists.
     */
    static String variant(byte[] bytes) {
        ByteBuffer value = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        int header = value.get() & 0xFF;
        if ((header & 3) == 1) {
            return text(value, header >> 2);
        } else if ((header & 3) != 0) {
            throw new IllegalArgumentException("Unexpected kind of SQL_VARIANT value");
        }
        return switch (header >> 2) {
            case 0 -> null;
            case 1 -> "1"; // BIT
            case 2 -> "0";
            case 3 -> String.valueOf(value.get());
            case 4 -> String.valueOf(value.getShort());
            case 5 -> String.valueOf(value.getInt());
            case 6 -> String.valueOf(value.getLong());
            case 7 -> String.valueOf(value.getDouble());
            case 8 -> decimal(value, 4);
            case 9 -> decimal(value, 8);
            case 10 -> decimal(value, 16);
            case 11 -> LocalDate.ofEpochDay(value.getInt()).toString();
            case 12 -> instant(value.getLong(), 1_000_000).atOffset(ZoneOffset.UTC).toString();
            case 13 -> instant(value.getLong(), 1_000_000).atOffset(ZoneOffset.UTC).toLocalDateTime().toString();
            case 14 -> String.valueOf(value.getFloat());
            case 15 -> "0x" + HexFormat.of().withUpperCase().formatHex(bytes, 5, 5 + value.getInt());
            case 16 -> text(value, value.getInt());
            case 17 -> LocalTime.MIDNIGHT.plus(value.getLong(), ChronoUnit.MICROS).toString();
            case 18 -> instant(value.getLong(), 1_000_000_000).atOffset(ZoneOffset.UTC).toString();
            case 19 -> instant(value.getLong(), 1_000_000_000).atOffset(ZoneOffset.UTC).toLocalDateTime().toString();
            case 20 -> {
                value.order(ByteOrder.BIG_ENDIAN);
                yield new UUID(value.getLong(), value.getLong()).toString();
            }
            default -> throw new IllegalArgumentException("Unexpected type of SQL_VARIANT value: " + (header >> 2));
        };
    }

    private static String text(ByteBuffer value, int length) {
        return new String(value.array(), value.position(), length, StandardCharsets.UTF_8);
    }

    private static String decimal(ByteBuffer value, int width) {
        int scale = value.get();
        byte[] unscaled = new byte[width];
        for (int i = width - 1; i >= 0; i--) {
            unscaled[i] = value.get();
        }
        return new BigDecimal(new BigInteger(unscaled), scale).toPlainString();
    }

    private static Instant instant(long value, long perSecond) {
        return Instant.ofEpochSecond(Math.floorDiv(value, perSecond), Math.floorMod(value, perSecond) * (1_000_000_000L / perSecond));
    }
}
