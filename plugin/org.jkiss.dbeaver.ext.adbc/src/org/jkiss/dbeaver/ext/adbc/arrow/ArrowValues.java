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

import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.util.MemoryUtil;
import org.apache.arrow.vector.*;
import org.apache.arrow.vector.complex.FixedSizeListVector;
import org.apache.arrow.vector.complex.LargeListVector;
import org.apache.arrow.vector.complex.ListVector;
import org.apache.arrow.vector.complex.MapVector;
import org.apache.arrow.vector.complex.StructVector;
import org.apache.arrow.vector.types.FloatingPointPrecision;
import org.apache.arrow.vector.types.TimeUnit;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.util.Text;

import java.nio.charset.StandardCharsets;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Converts Arrow vectors into the Java objects DBeaver value handlers expect.
 */
public final class ArrowValues {

    private ArrowValues() {
    }

    public static ArrowColumnReader reader(FieldVector vector) {
        ArrowColumnReader raw = rawReader(vector);
        return row -> vector.isNull(row) ? null : raw.read(row);
    }

    /**
     * Converts the first {@code rowCount} values of one batch column to Java objects in a single pass.
     * Fixed-width numeric columns are read straight from the data buffer after one bounds check for the
     * whole batch, which avoids Arrow's per-value bounds and null checks and the per-cell reader call.
     * Every other type goes through {@link #reader(FieldVector)}.
     */
    public static Object[] readColumn(FieldVector vector, int rowCount) {
        Object[] out = new Object[rowCount];
        if (!readFixedWidth(vector, rowCount, out)) {
            ArrowColumnReader reader = reader(vector);
            for (int row = 0; row < rowCount; row++) {
                out[row] = reader.read(row);
            }
        }
        return out;
    }

    private static boolean readFixedWidth(FieldVector vector, int rowCount, Object[] out) {
        int width;
        if (vector instanceof BigIntVector || vector instanceof Float8Vector) {
            width = 8;
        } else if (vector instanceof IntVector || vector instanceof Float4Vector) {
            width = 4;
        } else if (vector instanceof SmallIntVector) {
            width = 2;
        } else if (vector instanceof TinyIntVector) {
            width = 1;
        } else {
            return false;
        }
        if (rowCount > vector.getValueCount()) {
            return false;
        }
        ArrowBuf data = vector.getDataBuffer();
        if (data.capacity() < (long) rowCount * width) {
            return false;
        }
        long address = data.memoryAddress();
        boolean nullable = vector.getNullCount() > 0;
        if (vector instanceof BigIntVector) {
            for (int row = 0; row < rowCount; row++) {
                out[row] = nullable && vector.isNull(row) ? null : MemoryUtil.getLong(address + 8L * row);
            }
        } else if (vector instanceof Float8Vector) {
            for (int row = 0; row < rowCount; row++) {
                out[row] = nullable && vector.isNull(row) ? null : Double.longBitsToDouble(MemoryUtil.getLong(address + 8L * row));
            }
        } else if (vector instanceof IntVector) {
            for (int row = 0; row < rowCount; row++) {
                out[row] = nullable && vector.isNull(row) ? null : MemoryUtil.getInt(address + 4L * row);
            }
        } else if (vector instanceof Float4Vector) {
            for (int row = 0; row < rowCount; row++) {
                out[row] = nullable && vector.isNull(row) ? null : Float.intBitsToFloat(MemoryUtil.getInt(address + 4L * row));
            }
        } else if (vector instanceof SmallIntVector) {
            for (int row = 0; row < rowCount; row++) {
                out[row] = nullable && vector.isNull(row) ? null : MemoryUtil.getShort(address + 2L * row);
            }
        } else {
            for (int row = 0; row < rowCount; row++) {
                out[row] = nullable && vector.isNull(row) ? null : MemoryUtil.getByte(address + row);
            }
        }
        return true;
    }

    private static ArrowColumnReader rawReader(FieldVector vector) {
        if (vector instanceof BitVector v) {
            return row -> v.get(row) != 0;
        } else if (vector instanceof TinyIntVector v) {
            return v::get;
        } else if (vector instanceof SmallIntVector v) {
            return v::get;
        } else if (vector instanceof IntVector v) {
            return v::get;
        } else if (vector instanceof BigIntVector v) {
            return v::get;
        } else if (vector instanceof UInt1Vector v) {
            return row -> (short) (v.get(row) & 0xFF);
        } else if (vector instanceof UInt2Vector v) {
            return row -> (int) v.get(row);
        } else if (vector instanceof UInt4Vector v) {
            return row -> v.get(row) & 0xFFFFFFFFL;
        } else if (vector instanceof UInt8Vector v) {
            return v::getObjectNoOverflow;
        } else if (vector instanceof Float4Vector v) {
            return v::get;
        } else if (vector instanceof Float8Vector v) {
            return v::get;
        } else if (vector instanceof DecimalVector v) {
            return v::getObject;
        } else if (vector instanceof Decimal256Vector v) {
            return v::getObject;
        } else if (vector instanceof VarCharVector v) {
            return row -> new String(v.get(row), StandardCharsets.UTF_8);
        } else if (vector instanceof LargeVarCharVector v) {
            return row -> new String(v.get(row), StandardCharsets.UTF_8);
        } else if (vector instanceof ViewVarCharVector v) {
            return row -> new String(v.get(row), StandardCharsets.UTF_8);
        } else if (vector instanceof VarBinaryVector v) {
            return v::get;
        } else if (vector instanceof LargeVarBinaryVector v) {
            return v::get;
        } else if (vector instanceof FixedSizeBinaryVector v) {
            return v::get;
        } else if (vector instanceof DateDayVector v) {
            return row -> LocalDate.ofEpochDay(v.get(row));
        } else if (vector instanceof DateMilliVector v) {
            return row -> LocalDate.ofEpochDay(Math.floorDiv(v.get(row), 86_400_000L));
        } else if (vector instanceof TimeSecVector v) {
            return row -> LocalTime.ofSecondOfDay(v.get(row));
        } else if (vector instanceof TimeMilliVector v) {
            return row -> LocalTime.ofNanoOfDay(v.get(row) * 1_000_000L);
        } else if (vector instanceof TimeMicroVector v) {
            return row -> LocalTime.ofNanoOfDay(v.get(row) * 1_000L);
        } else if (vector instanceof TimeNanoVector v) {
            return row -> LocalTime.ofNanoOfDay(v.get(row));
        } else if (vector instanceof TimeStampVector v) {
            return timestampReader(v);
        } else if (vector instanceof MapVector v) {
            return row -> mapValue(v.getObject(row));
        } else if (vector instanceof ListVector
            || vector instanceof LargeListVector
            || vector instanceof FixedSizeListVector
            || vector instanceof StructVector) {
            return row -> plain(vector.getObject(row));
        } else if (vector instanceof NullVector) {
            return row -> null;
        }
        return row -> plain(vector.getObject(row));
    }

    private static ArrowColumnReader timestampReader(TimeStampVector v) {
        ArrowType.Timestamp type = (ArrowType.Timestamp) v.getField().getType();
        TimeUnit unit = type.getUnit();
        if (type.getTimezone() == null) {
            return row -> LocalDateTime.ofInstant(toInstant(v.get(row), unit), ZoneOffset.UTC);
        }
        ZoneId zone = ZoneId.of(type.getTimezone());
        return row -> OffsetDateTime.ofInstant(toInstant(v.get(row), unit), zone);
    }

    // Arrow maps are lists of key/value structs
    private static Object mapValue(Object entries) {
        Map<Object, Object> result = new LinkedHashMap<>();
        if (entries instanceof List<?> list) {
            for (Object entry : list) {
                Map<?, ?> kv = (Map<?, ?>) entry;
                result.put(plain(kv.get(MapVector.KEY_NAME)), plain(kv.get(MapVector.VALUE_NAME)));
            }
        }
        return result;
    }

    private static Instant toInstant(long value, TimeUnit unit) {
        return switch (unit) {
            case SECOND -> Instant.ofEpochSecond(value);
            case MILLISECOND -> Instant.ofEpochMilli(value);
            case MICROSECOND -> Instant.ofEpochSecond(Math.floorDiv(value, 1_000_000L), Math.floorMod(value, 1_000_000L) * 1_000L);
            case NANOSECOND -> Instant.ofEpochSecond(Math.floorDiv(value, 1_000_000_000L), Math.floorMod(value, 1_000_000_000L));
        };
    }

    // Nested getObject() results use Arrow Text and Json* collections; normalize them to plain Java types.
    private static Object plain(Object value) {
        if (value instanceof Text text) {
            return text.toString();
        } else if (value instanceof Map<?, ?> map) {
            Map<String, Object> result = new LinkedHashMap<>();
            map.forEach((k, v) -> result.put(String.valueOf(plain(k)), plain(v)));
            return result;
        } else if (value instanceof List<?> list) {
            List<Object> result = new ArrayList<>(list.size());
            for (Object item : list) {
                result.add(plain(item));
            }
            return result;
        }
        return value;
    }

    public static ArrowColumnType columnType(Field field) {
        ArrowType type = field.getType();
        return switch (type.getTypeID()) {
            case Bool -> simple("BOOLEAN", Types.BOOLEAN, "BOOLEAN");
            case Int -> {
                ArrowType.Int t = (ArrowType.Int) type;
                String prefix = t.getIsSigned() ? "" : "U";
                yield switch (t.getBitWidth()) {
                    case 8 -> simple(prefix + "TINYINT", Types.TINYINT, "NUMERIC");
                    case 16 -> simple(prefix + "SMALLINT", Types.SMALLINT, "NUMERIC");
                    case 32 -> simple(prefix + "INTEGER", Types.INTEGER, "NUMERIC");
                    default -> simple(prefix + "BIGINT", Types.BIGINT, "NUMERIC");
                };
            }
            case FloatingPoint -> ((ArrowType.FloatingPoint) type).getPrecision() == FloatingPointPrecision.DOUBLE
                ? simple("DOUBLE", Types.DOUBLE, "NUMERIC")
                : simple("FLOAT", Types.FLOAT, "NUMERIC");
            case Decimal -> {
                ArrowType.Decimal t = (ArrowType.Decimal) type;
                yield new ArrowColumnType(
                    "DECIMAL(" + t.getPrecision() + "," + t.getScale() + ")",
                    Types.DECIMAL, "NUMERIC", t.getPrecision(), t.getScale(), 0);
            }
            case Utf8, LargeUtf8, Utf8View -> simple("VARCHAR", Types.VARCHAR, "STRING");
            case Binary, LargeBinary, BinaryView, FixedSizeBinary -> simple("BLOB", Types.VARBINARY, "BINARY");
            case Date -> simple("DATE", Types.DATE, "DATETIME");
            case Time -> simple("TIME", Types.TIME, "DATETIME");
            case Timestamp -> ((ArrowType.Timestamp) type).getTimezone() == null
                ? simple("TIMESTAMP", Types.TIMESTAMP, "DATETIME")
                : simple("TIMESTAMP WITH TIME ZONE", Types.TIMESTAMP_WITH_TIMEZONE, "DATETIME");
            case Interval, Duration -> simple("INTERVAL", Types.OTHER, "STRING");
            case List, LargeList, FixedSizeList, ListView, LargeListView -> simple("LIST", Types.ARRAY, "ARRAY");
            case Struct -> simple("STRUCT", Types.STRUCT, "STRUCT");
            case Map -> simple("MAP", Types.OTHER, "OBJECT");
            case Null -> simple("NULL", Types.NULL, "UNKNOWN");
            default -> simple(type.toString(), Types.OTHER, "OBJECT");
        };
    }

    private static ArrowColumnType simple(String name, int sqlType, String kind) {
        return new ArrowColumnType(name, sqlType, kind, null, null, 0);
    }
}
