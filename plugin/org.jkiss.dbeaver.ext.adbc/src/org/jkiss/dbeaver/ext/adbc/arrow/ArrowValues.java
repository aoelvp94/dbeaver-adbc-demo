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
import org.apache.arrow.vector.dictionary.Dictionary;
import org.apache.arrow.vector.dictionary.DictionaryProvider;
import org.apache.arrow.vector.types.FloatingPointPrecision;
import org.apache.arrow.vector.types.TimeUnit;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.util.Text;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Converts Arrow vectors into the Java objects DBeaver value handlers expect.
 */
public final class ArrowValues {

    /** Longer batches of text are read value by value, to not hold a second copy of them. */
    private static final int MAX_TEXT_BYTES = 16 << 20;

    private ArrowValues() {
    }

    public static ArrowColumnReader reader(FieldVector vector) {
        return reader(vector, null);
    }

    /**
     * As {@link #reader(FieldVector)}, decoding dictionary-encoded vectors (such as DuckDB ENUM), at any nesting depth,
     * to their values through {@code dictionaries}, which is the {@code ArrowReader} the batch came from.
     */
    public static ArrowColumnReader reader(FieldVector vector, DictionaryProvider dictionaries) {
        Dictionary dictionary = dictionary(vector.getField(), dictionaries);
        if (dictionary != null && vector instanceof BaseIntVector indices) {
            ArrowColumnReader values = reader(dictionary.getVector(), dictionaries);
            return row -> vector.isNull(row) ? null : values.read((int) indices.getValueAsLong(row));
        }
        ArrowColumnReader arrow = rawReader(vector, dictionaries);
        ArrowColumnReader postgres = PostgresTypes.reader(vector.getField(), arrow);
        ArrowColumnReader raw = postgres == null ? arrow : postgres;
        return row -> vector.isNull(row) ? null : raw.read(row);
    }

    /**
     * Converts the first {@code rowCount} values of one batch column to Java objects in a single pass.
     * Numbers, texts, booleans, dates and timestamps are read straight from the data buffer after one bounds check
     * for all rows, which avoids Arrow's per-value bounds and null checks and the per-cell reader call.
     * Every other type goes through {@link #reader(FieldVector)}.
     */
    public static Object[] readColumn(FieldVector vector, int rowCount) {
        return readColumn(vector, rowCount, null);
    }

    /**
     * As {@link #readColumn(FieldVector, int)}, decoding dictionaries as {@link #reader(FieldVector, DictionaryProvider)} does.
     */
    public static Object[] readColumn(FieldVector vector, int rowCount, DictionaryProvider dictionaries) {
        return readColumn(vector, 0, rowCount, dictionaries);
    }

    /**
     * As {@link #readColumn(FieldVector, int, DictionaryProvider)}, for {@code rowCount} rows from {@code firstRow} on.
     */
    public static Object[] readColumn(FieldVector vector, int firstRow, int rowCount, DictionaryProvider dictionaries) {
        Object[] out = new Object[rowCount];
        if (dictionary(vector.getField(), dictionaries) != null
            || !(readFixedWidth(vector, firstRow, rowCount, out) || readOther(vector, firstRow, rowCount, out))) {
            ArrowColumnReader reader = reader(vector, dictionaries);
            for (int i = 0; i < rowCount; i++) {
                out[i] = reader.read(firstRow + i);
            }
        }
        return out;
    }

    /** The dictionary of a dictionary-encoded field, or null. */
    public static Dictionary dictionary(Field field, DictionaryProvider dictionaries) {
        if (field.getDictionary() == null || dictionaries == null) {
            return null;
        }
        return dictionaries.lookup(field.getDictionary().getId());
    }

    private static boolean readFixedWidth(FieldVector vector, int firstRow, int rowCount, Object[] out) {
        int width;
        if (vector.getField().getType() instanceof ArrowType.Decimal) {
            return false; // see ShortDecimals
        } else if (vector instanceof BigIntVector || vector instanceof Float8Vector) {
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
        long endRow = (long) firstRow + rowCount;
        if (firstRow < 0 || endRow > vector.getValueCount()) {
            return false;
        }
        ArrowBuf data = vector.getDataBuffer();
        if (data.capacity() < endRow * width) {
            return false;
        }
        long address = data.memoryAddress() + (long) firstRow * width;
        boolean nullable = hasNulls(vector, firstRow, rowCount);
        if (vector instanceof BigIntVector) {
            for (int row = 0; row < rowCount; row++) {
                out[row] = nullable && vector.isNull(firstRow + row) ? null : MemoryUtil.getLong(address + 8L * row);
            }
        } else if (vector instanceof Float8Vector) {
            for (int row = 0; row < rowCount; row++) {
                out[row] = nullable && vector.isNull(firstRow + row) ? null : Double.longBitsToDouble(MemoryUtil.getLong(address + 8L * row));
            }
        } else if (vector instanceof IntVector) {
            for (int row = 0; row < rowCount; row++) {
                out[row] = nullable && vector.isNull(firstRow + row) ? null : MemoryUtil.getInt(address + 4L * row);
            }
        } else if (vector instanceof Float4Vector) {
            for (int row = 0; row < rowCount; row++) {
                out[row] = nullable && vector.isNull(firstRow + row) ? null : Float.intBitsToFloat(MemoryUtil.getInt(address + 4L * row));
            }
        } else if (vector instanceof SmallIntVector) {
            for (int row = 0; row < rowCount; row++) {
                out[row] = nullable && vector.isNull(firstRow + row) ? null : MemoryUtil.getShort(address + 2L * row);
            }
        } else {
            for (int row = 0; row < rowCount; row++) {
                out[row] = nullable && vector.isNull(firstRow + row) ? null : MemoryUtil.getByte(address + row);
            }
        }
        return true;
    }

    /** As {@link #readFixedWidth}, for types whose Java object takes more than one read. False: use the per-cell reader. */
    private static boolean readOther(FieldVector vector, int firstRow, int rowCount, Object[] out) {
        if (firstRow < 0 || (long) firstRow + rowCount > vector.getValueCount()) {
            return false;
        }
        if (vector instanceof VarCharVector v && !isMariaDBDecimal(v.getField())) {
            return readTexts(v, firstRow, rowCount, out);
        } else if (vector instanceof BitVector v) {
            return readBooleans(v, firstRow, rowCount, out);
        } else if (vector.getField().getType() instanceof ArrowType.Decimal type && type.getBitWidth() <= 128) {
            return readDecimals(vector, type, firstRow, rowCount, out);
        } else if (vector instanceof DateDayVector v) {
            return readDates(v, firstRow, rowCount, out);
        } else if (vector instanceof TimeStampVector v) {
            return readTimestamps(v, firstRow, rowCount, out);
        } else if (vector instanceof TimeSecVector || vector instanceof TimeMilliVector
            || vector instanceof TimeMicroVector || vector instanceof TimeNanoVector) {
            return readTimes(vector, firstRow, rowCount, out);
        } else if (vector instanceof VarBinaryVector v && !isMySQLBit(v.getField()) && PostgresTypes.textType(v.getField()) == null) {
            return readBinaries(v, firstRow, rowCount, out);
        } else if (vector instanceof FixedSizeBinaryVector v && isUuid(v.getField())) {
            return readUuids(v, firstRow, rowCount, out);
        }
        return false;
    }

    /** Copies the bytes of all rows at once instead of one array per value. */
    private static boolean readTexts(VarCharVector vector, int firstRow, int rowCount, Object[] out) {
        ArrowBuf offsets = vector.getOffsetBuffer();
        if (rowCount == 0 || offsets.capacity() < ((long) firstRow + rowCount + 1) * 4) {
            return false;
        }
        long address = offsets.memoryAddress() + 4L * firstRow;
        int first = MemoryUtil.getInt(address);
        int last = MemoryUtil.getInt(address + 4L * rowCount);
        if (first < 0 || last < first || last > vector.getDataBuffer().capacity() || last - first > MAX_TEXT_BYTES) {
            return false;
        }
        byte[] bytes = new byte[last - first];
        vector.getDataBuffer().getBytes(first, bytes);
        boolean nullable = hasNulls(vector, firstRow, rowCount);
        int start = first;
        for (int row = 0; row < rowCount; row++) {
            int end = MemoryUtil.getInt(address + 4L * row + 4);
            if (!nullable || !vector.isNull(firstRow + row)) {
                out[row] = new String(bytes, start - first, end - start, StandardCharsets.UTF_8);
            }
            start = end;
        }
        return true;
    }

    private static boolean readBooleans(BitVector vector, int firstRow, int rowCount, Object[] out) {
        ArrowBuf data = vector.getDataBuffer();
        if (data.capacity() * 8 < (long) firstRow + rowCount) {
            return false;
        }
        long address = data.memoryAddress();
        boolean nullable = hasNulls(vector, firstRow, rowCount);
        for (int row = 0; row < rowCount; row++) {
            int index = firstRow + row;
            if (!nullable || !vector.isNull(index)) {
                out[row] = (MemoryUtil.getByte(address + (index >> 3)) >> (index & 7) & 1) != 0;
            }
        }
        return true;
    }

    private static boolean readBinaries(VarBinaryVector vector, int firstRow, int rowCount, Object[] out) {
        ArrowBuf offsets = vector.getOffsetBuffer();
        ArrowBuf data = vector.getDataBuffer();
        if (offsets.capacity() < ((long) firstRow + rowCount + 1) * 4) {
            return false;
        }
        long address = offsets.memoryAddress() + 4L * firstRow;
        boolean nullable = hasNulls(vector, firstRow, rowCount);
        for (int row = 0; row < rowCount; row++) {
            if (!nullable || !vector.isNull(firstRow + row)) {
                int start = MemoryUtil.getInt(address + 4L * row);
                byte[] value = new byte[MemoryUtil.getInt(address + 4L * row + 4) - start];
                data.getBytes(start, value);
                out[row] = value;
            }
        }
        return true;
    }

    private static boolean readUuids(FixedSizeBinaryVector vector, int firstRow, int rowCount, Object[] out) {
        ArrowBuf data = vector.getDataBuffer();
        if (data.capacity() < ((long) firstRow + rowCount) * 16) {
            return false;
        }
        long address = data.memoryAddress() + 16L * firstRow;
        boolean nullable = hasNulls(vector, firstRow, rowCount);
        for (int row = 0; row < rowCount; row++) {
            if (!nullable || !vector.isNull(firstRow + row)) {
                out[row] = new UUID(
                    Long.reverseBytes(MemoryUtil.getLong(address + 16L * row)),
                    Long.reverseBytes(MemoryUtil.getLong(address + 16L * row + 8))).toString();
            }
        }
        return true;
    }

    private static boolean readTimes(FieldVector vector, int firstRow, int rowCount, Object[] out) {
        ArrowType.Time type = (ArrowType.Time) vector.getField().getType();
        int width = type.getBitWidth() / 8;
        ArrowBuf data = vector.getDataBuffer();
        if (data.capacity() < ((long) firstRow + rowCount) * width) {
            return false;
        }
        long nanos = 1_000_000_000L / perSecond(type.getUnit());
        long address = data.memoryAddress() + (long) firstRow * width;
        boolean nullable = hasNulls(vector, firstRow, rowCount);
        for (int row = 0; row < rowCount; row++) {
            if (!nullable || !vector.isNull(firstRow + row)) {
                out[row] = time(nanos * (width == 4 ? MemoryUtil.getInt(address + 4L * row) : MemoryUtil.getLong(address + 8L * row)));
            }
        }
        return true;
    }

    private static long perSecond(TimeUnit unit) {
        return switch (unit) {
            case SECOND -> 1L;
            case MILLISECOND -> 1_000L;
            case MICROSECOND -> 1_000_000L;
            case NANOSECOND -> 1_000_000_000L;
        };
    }

    /** Most values fit in 64 bits, which needs no BigInteger. Some drivers send only 4 or 8 bytes, see {@link ShortDecimals}. */
    private static boolean readDecimals(FieldVector vector, ArrowType.Decimal type, int firstRow, int rowCount, Object[] out) {
        ArrowBuf data = vector.getDataBuffer();
        int width = type.getBitWidth() / 8;
        if (data.capacity() < ((long) firstRow + rowCount) * width) {
            return false;
        }
        long address = data.memoryAddress() + (long) firstRow * width;
        int scale = type.getScale();
        boolean nullable = hasNulls(vector, firstRow, rowCount);
        if (width < 16) {
            for (int row = 0; row < rowCount; row++) {
                if (!nullable || !vector.isNull(firstRow + row)) {
                    out[row] = BigDecimal.valueOf(
                        width == 4 ? MemoryUtil.getInt(address + 4L * row) : MemoryUtil.getLong(address + 8L * row), scale);
                }
            }
            return true;
        }
        for (int row = 0; row < rowCount; row++) {
            if (!nullable || !vector.isNull(firstRow + row)) {
                long low = MemoryUtil.getLong(address + 16L * row);
                long high = MemoryUtil.getLong(address + 16L * row + 8);
                out[row] = high == low >> 63 ? BigDecimal.valueOf(low, scale) : (BigDecimal) vector.getObject(firstRow + row);
            }
        }
        return true;
    }

    private static boolean readDates(DateDayVector vector, int firstRow, int rowCount, Object[] out) {
        ArrowBuf data = vector.getDataBuffer();
        if (data.capacity() < ((long) firstRow + rowCount) * 4) {
            return false;
        }
        long address = data.memoryAddress() + 4L * firstRow;
        boolean nullable = hasNulls(vector, firstRow, rowCount);
        for (int row = 0; row < rowCount; row++) {
            if (!nullable || !vector.isNull(firstRow + row)) {
                out[row] = LocalDate.ofEpochDay(MemoryUtil.getInt(address + 4L * row));
            }
        }
        return true;
    }

    private static boolean readTimestamps(TimeStampVector vector, int firstRow, int rowCount, Object[] out) {
        ArrowType.Timestamp type = (ArrowType.Timestamp) vector.getField().getType();
        ArrowBuf data = vector.getDataBuffer();
        if (data.capacity() < ((long) firstRow + rowCount) * 8) {
            return false;
        }
        long perSecond = perSecond(type.getUnit());
        int nanos = (int) (1_000_000_000L / perSecond);
        long address = data.memoryAddress() + 8L * firstRow;
        boolean nullable = hasNulls(vector, firstRow, rowCount);
        ZoneOffsets offsets = type.getTimezone() == null || SqlServerTypes.isLocalTime(vector.getField()) ? null : new ZoneOffsets(ZoneId.of(type.getTimezone()));
        for (int row = 0; row < rowCount; row++) {
            if (!nullable || !vector.isNull(firstRow + row)) {
                long value = MemoryUtil.getLong(address + 8L * row);
                long second = Math.floorDiv(value, perSecond);
                int nano = (int) Math.floorMod(value, perSecond) * nanos;
                out[row] = offsets == null ? LocalDateTime.ofEpochSecond(second, nano, ZoneOffset.UTC) : offsets.toDateTime(second, nano);
            }
        }
        return true;
    }

    /** Looks only at the given rows, as a batch can be much larger; may count up to 7 rows before them. */
    private static boolean hasNulls(FieldVector vector, int firstRow, int rowCount) {
        int firstByte = firstRow / 8;
        int bits = firstRow % 8 + rowCount;
        return BitVectorHelper.getNullCount(vector.getValidityBuffer().slice(firstByte, (bits + 7) / 8), bits) > 0;
    }

    private static ArrowColumnReader rawReader(FieldVector vector, DictionaryProvider dictionaries) {
        if (vector.getField().getType() instanceof ArrowType.Decimal type && type.getBitWidth() <= 128) {
            return decimalReader(vector, type);
        } else if (vector instanceof BitVector v) {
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
        } else if (vector instanceof Decimal256Vector v) {
            return v::getObject;
        } else if (vector instanceof VarCharVector v) {
            return isMariaDBDecimal(v.getField()) ? row -> new BigDecimal(new String(v.get(row), StandardCharsets.UTF_8))
                : row -> new String(v.get(row), StandardCharsets.UTF_8);
        } else if (vector instanceof LargeVarCharVector v) {
            return row -> new String(v.get(row), StandardCharsets.UTF_8);
        } else if (vector instanceof ViewVarCharVector v) {
            return row -> new String(v.get(row), StandardCharsets.UTF_8);
        } else if (vector instanceof VarBinaryVector v) {
            return isMySQLBit(v.getField()) ? row -> bits(v.get(row)) : v::get;
        } else if (vector instanceof LargeVarBinaryVector v) {
            return v::get;
        } else if (vector instanceof FixedSizeBinaryVector v) {
            return isUuid(v.getField()) ? row -> uuid(v.get(row)) : v::get;
        } else if (vector instanceof DurationVector v && isMariaDBTime(v.getField())) {
            return row -> time(v.getObject(row));
        } else if (vector instanceof DateDayVector v) {
            return row -> LocalDate.ofEpochDay(v.get(row));
        } else if (vector instanceof DateMilliVector v) {
            return row -> LocalDate.ofEpochDay(Math.floorDiv(v.get(row), 86_400_000L));
        } else if (vector instanceof TimeSecVector v) {
            return row -> time(v.get(row) * 1_000_000_000L);
        } else if (vector instanceof TimeMilliVector v) {
            return row -> time(v.get(row) * 1_000_000L);
        } else if (vector instanceof TimeMicroVector v) {
            return row -> time(v.get(row) * 1_000L);
        } else if (vector instanceof TimeNanoVector v) {
            return row -> time(v.get(row));
        } else if (vector instanceof TimeStampVector v) {
            return timestampReader(v);
        } else if (vector instanceof MapVector v) {
            // Arrow maps are lists of key/value structs; checked before ListVector, which MapVector extends
            List<FieldVector> entry = ((StructVector) v.getDataVector()).getChildrenFromFields();
            ArrowColumnReader key = reader(entry.get(0), dictionaries);
            ArrowColumnReader value = reader(entry.get(1), dictionaries);
            return row -> {
                Map<Object, Object> result = new NestedMap<>();
                for (int i = v.getElementStartIndex(row), end = v.getElementEndIndex(row); i < end; i++) {
                    result.put(key.read(i), value.read(i));
                }
                return result;
            };
        } else if (vector instanceof ListVector v) {
            ArrowColumnReader element = reader(v.getDataVector(), dictionaries);
            return row -> elements(element, v.getElementStartIndex(row), v.getElementEndIndex(row));
        } else if (vector instanceof LargeListVector v) {
            ArrowColumnReader element = reader(v.getDataVector(), dictionaries);
            return row -> elements(element, Math.toIntExact(v.getElementStartIndex(row)), Math.toIntExact(v.getElementEndIndex(row)));
        } else if (vector instanceof FixedSizeListVector v) {
            ArrowColumnReader element = reader(v.getDataVector(), dictionaries);
            int size = v.getListSize();
            return row -> elements(element, row * size, row * size + size);
        } else if (vector instanceof StructVector v && SqlServerTypes.isVariant(v.getField())) {
            ArrowColumnReader value = reader(v.getChild("value"), dictionaries);
            return row -> SqlServerTypes.variant((byte[]) value.read(row));
        } else if (vector instanceof StructVector v && isTimestampWithOffset(v.getField())) {
            ArrowColumnReader time = reader(v.getChild("timestamp"), dictionaries);
            ArrowColumnReader minutes = reader(v.getChild("offset_minutes"), dictionaries);
            return row -> ((OffsetDateTime) time.read(row)).withOffsetSameInstant(
                ZoneOffset.ofTotalSeconds(((Number) minutes.read(row)).intValue() * 60));
        } else if (vector instanceof StructVector v) {
            // Child by child, so NULL fields stay in the map and nested values use the same readers as columns
            List<FieldVector> children = v.getChildrenFromFields();
            String[] names = new String[children.size()];
            ArrowColumnReader[] readers = new ArrowColumnReader[children.size()];
            for (int i = 0; i < names.length; i++) {
                names[i] = children.get(i).getName();
                readers[i] = reader(children.get(i), dictionaries);
            }
            return row -> {
                Map<String, Object> result = new NestedMap<>();
                for (int i = 0; i < names.length; i++) {
                    result.put(names[i], readers[i].read(row));
                }
                return result;
            };
        } else if (vector instanceof NullVector) {
            return row -> null;
        }
        return row -> plain(vector.getObject(row));
    }

    /** Arrow Java reads 16 bytes per value even if the driver sends decimals of 4 or 8 bytes, as the MySQL one does. */
    private static ArrowColumnReader decimalReader(FieldVector v, ArrowType.Decimal type) {
        int scale = type.getScale();
        return switch (type.getBitWidth()) {
            case 32 -> row -> BigDecimal.valueOf(v.getDataBuffer().getInt(4L * row), scale);
            case 64 -> row -> BigDecimal.valueOf(v.getDataBuffer().getLong(8L * row), scale);
            default -> v::getObject;
        };
    }

    /** MySQL compares BIT values with numbers. The driver returns their bytes, without the number of bits. */
    private static boolean isMySQLBit(Field field) {
        return field.getType() instanceof ArrowType.Binary && "BIT".equalsIgnoreCase(field.getMetadata().get("sql.database_type_name"));
    }

    private static Object bits(byte[] bytes) {
        BigInteger value = new BigInteger(1, bytes);
        return value.bitLength() < 64 ? (Object) value.longValue() : value;
    }

    /** The drivers of ClickHouse and Trino return the 16 bytes of a UUID. */
    private static boolean isUuid(Field field) {
        return field.getType() instanceof ArrowType.FixedSizeBinary type && type.getByteWidth() == 16
            && "arrow.uuid".equals(field.getMetadata().get("ARROW:extension:name"))
            && PostgresTypes.textType(field) == null; // converted there
    }

    private static boolean isTimestampWithOffset(Field field) {
        return "arrow.timestamp_with_offset".equals(field.getMetadata().get("ARROW:extension:name"));
    }

    private static String uuid(byte[] bytes) {
        ByteBuffer buffer = ByteBuffer.wrap(bytes);
        return new UUID(buffer.getLong(), buffer.getLong()).toString();
    }

    /** A MariaDB TIME can be negative or longer than a day, so it is not a Java time. This is its text in MariaDB. */
    private static boolean isMariaDBTime(Field field) {
        return field.getType() instanceof ArrowType.Duration && "time_duration".equals(field.getMetadata().get("mariadb.native_type"));
    }

    /** The driver returns a DECIMAL with more than 38 digits as text. */
    private static boolean isMariaDBDecimal(Field field) {
        return field.getType() instanceof ArrowType.Utf8 && "string".equals(field.getMetadata().get("mariadb.arrow_fallback"))
            && "DECIMAL".equalsIgnoreCase(field.getMetadata().get("sql.database_type_name"));
    }

    private static boolean isMySQLGeometry(Field field) {
        return "true".equals(field.getMetadata().get("mysql.is_spatial")) || "true".equals(field.getMetadata().get("mariadb.is_spatial"));
    }

    private static String time(Duration value) {
        Duration time = value.abs();
        String text = String.format("%s%02d:%02d:%02d", value.isNegative() ? "-" : "", time.toHours(), time.toMinutesPart(), time.toSecondsPart());
        return time.getNano() == 0 ? text : text + String.format(".%06d", time.getNano() / 1000);
    }

    private static ArrowColumnReader timestampReader(TimeStampVector v) {
        ArrowType.Timestamp type = (ArrowType.Timestamp) v.getField().getType();
        TimeUnit unit = type.getUnit();
        if (type.getTimezone() == null || SqlServerTypes.isLocalTime(v.getField())) {
            return row -> LocalDateTime.ofInstant(toInstant(v.get(row), unit), ZoneOffset.UTC);
        }
        ZoneId zone = ZoneId.of(type.getTimezone());
        return row -> OffsetDateTime.ofInstant(toInstant(v.get(row), unit), zone);
    }

    private static List<Object> elements(ArrowColumnReader element, int start, int end) {
        List<Object> result = new ArrayList<>(end - start);
        for (int i = start; i < end; i++) {
            result.add(element.read(i));
        }
        return result;
    }

    // 24:00:00 is a valid SQL TIME (DuckDB, PostgreSQL) but not a LocalTime; map it to LocalTime.MAX as pgjdbc does
    private static LocalTime time(long nanoOfDay) {
        return nanoOfDay == 86_400_000_000_000L ? LocalTime.MAX : LocalTime.ofNanoOfDay(nanoOfDay);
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
            Map<String, Object> result = new NestedMap<>();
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
        ArrowColumnType arrowType = arrowColumnType(field);
        ArrowColumnType sqlServerType = SqlServerTypes.columnType(field, arrowType);
        return sqlServerType == null ? arrowType : sqlServerType;
    }

    private static ArrowColumnType arrowColumnType(Field field) {
        ArrowType type = field.getType();
        String postgresType = PostgresTypes.textType(field);
        if (postgresType != null) {
            return simple(postgresType, Types.OTHER, "STRING");
        } else if (type instanceof ArrowType.Int && PostgresTypes.isMoney(field)) {
            return simple("money", Types.DECIMAL, "NUMERIC");
        } else if (isMySQLBit(field)) {
            return simple("BIT", Types.BIGINT, "NUMERIC");
        } else if (isUuid(field)) {
            return simple("UUID", Types.OTHER, "STRING");
        } else if (isMariaDBTime(field)) {
            return simple("TIME", Types.OTHER, "STRING");
        } else if (isMariaDBDecimal(field)) {
            int precision = Integer.parseInt(field.getMetadata().get("sql.precision"));
            int scale = Integer.parseInt(field.getMetadata().get("sql.scale"));
            return new ArrowColumnType("DECIMAL(" + precision + "," + scale + ")", Types.DECIMAL, "NUMERIC", precision, scale, 0);
        } else if (isMySQLGeometry(field)) {
            return simple("GEOMETRY", Types.VARBINARY, "BINARY");
        } else if (isTimestampWithOffset(field)) {
            return simple("TIMESTAMP WITH TIME ZONE", Types.TIMESTAMP_WITH_TIMEZONE, "DATETIME");
        }
        ArrowColumnType clickHouseType = ClickHouseTypes.columnType(field);
        if (clickHouseType != null) {
            return clickHouseType;
        }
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

    static ArrowColumnType simple(String name, int sqlType, String kind) {
        return new ArrowColumnType(name, sqlType, kind, null, null, 0);
    }
}
