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

import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.chrono.IsoEra;
import java.time.temporal.ChronoField;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

/**
 * PostgreSQL types that have no Arrow equivalent. The PostgreSQL driver returns them in the server's binary format, with
 * the type name in the field metadata. They are converted to the text the server itself would show with
 * {@code DateStyle=ISO} and {@code TimeZone=UTC}.
 */
public final class PostgresTypes {

    private static final String TYPE_KEY = "POSTGRESQL:type";
    private static final String MONEY = "money";

    private static final int RANGE_EMPTY = 0x01;
    private static final int RANGE_LOWER_INCLUSIVE = 0x02;
    private static final int RANGE_UPPER_INCLUSIVE = 0x04;
    private static final int RANGE_LOWER_INFINITE = 0x08;
    private static final int RANGE_UPPER_INFINITE = 0x10;

    private static final long EPOCH_DAY = LocalDate.of(2000, 1, 1).toEpochDay();
    private static final long EPOCH_SECOND = EPOCH_DAY * 86_400;

    /** Converts one value, from the buffer's position up to its limit. */
    @FunctionalInterface
    private interface Decoder {
        String decode(ByteBuffer value);
    }

    private PostgresTypes() {
    }

    /** The type name if values of the field are converted to text here, or null. */
    static String textType(Field field) {
        String type = typeName(field);
        return isBinary(field) && decoder(type) != null ? type : null;
    }

    /** A reader that converts the values of {@code raw}, or null if the type is not converted. */
    static ArrowColumnReader reader(Field field, ArrowColumnReader raw) {
        Decoder decoder = isBinary(field) ? decoder(typeName(field)) : null;
        if (decoder == null) {
            return null;
        }
        return row -> raw.read(row) instanceof byte[] value ? text(decoder, value) : null;
    }

    private static String text(Decoder decoder, byte[] value) {
        try {
            return decoder.decode(ByteBuffer.wrap(value));
        } catch (RuntimeException e) {
            // Not the expected format: show the bytes, as the server does for bytea
            return "\\x" + HexFormat.of().formatHex(value);
        }
    }

    private static boolean isBinary(Field field) {
        return field.getType() instanceof ArrowType.Binary || field.getType() instanceof ArrowType.FixedSizeBinary;
    }

    private static String typeName(Field field) {
        String type = field.getMetadata() == null ? null : field.getMetadata().get(TYPE_KEY);
        if (type == null) {
            return null;
        }
        // The driver does not know the names of the built-in range types
        return switch (type) {
            case "unnamed<oid:3904>" -> "int4range";
            case "unnamed<oid:3906>" -> "numrange";
            case "unnamed<oid:3908>" -> "tsrange";
            case "unnamed<oid:3910>" -> "tstzrange";
            case "unnamed<oid:3912>" -> "daterange";
            case "unnamed<oid:3926>" -> "int8range";
            default -> type;
        };
    }

    private static Decoder decoder(String type) {
        if (type == null) {
            return null;
        }
        return switch (type) {
            case "uuid" -> v -> new UUID(v.getLong(), v.getLong()).toString();
            case "inet", "cidr" -> PostgresTypes::inet;
            case "macaddr", "macaddr8" -> v -> HexFormat.ofDelimiter(":").formatHex(bytes(v, v.remaining()));
            case "xml" -> v -> new String(bytes(v, v.remaining()), StandardCharsets.UTF_8);
            case "bit", "varbit" -> PostgresTypes::bits;
            case "timetz" -> v -> time(v.getLong()) + offset(-v.getInt());
            case "int4range", "int8range", "numrange", "tsrange", "tstzrange", "daterange" -> v -> range(v, bound(type));
            case "int4multirange", "int8multirange", "nummultirange", "tsmultirange", "tstzmultirange", "datemultirange" ->
                v -> multirange(v, bound(type.replace("multi", "")));
            default -> null;
        };
    }

    private static Decoder bound(String rangeType) {
        return switch (rangeType) {
            case "int4range" -> v -> Integer.toString(v.getInt());
            case "int8range" -> v -> Long.toString(v.getLong());
            case "numrange" -> PostgresTypes::numeric;
            case "tsrange" -> v -> timestamp(v.getLong(), "");
            case "tstzrange" -> v -> timestamp(v.getLong(), "+00");
            default -> v -> date(v.getInt());
        };
    }

    private static byte[] bytes(ByteBuffer value, int length) {
        byte[] result = new byte[length];
        value.get(result);
        return result;
    }

    private static String inet(ByteBuffer value) {
        value.get(); // Address family; the length says the same
        int prefix = value.get() & 0xFF;
        boolean cidr = value.get() != 0;
        byte[] address = bytes(value, value.get() & 0xFF);
        String text = address.length == 4 ? ipv4(address, 0) : ipv6(address);
        return cidr || prefix != address.length * 8 ? text + "/" + prefix : text;
    }

    private static String ipv4(byte[] address, int start) {
        try {
            return InetAddress.getByAddress(Arrays.copyOfRange(address, start, start + 4)).getHostAddress();
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException(e);
        }
    }

    /** Replaces the longest run of zero groups with "::", and shows an embedded IPv4 address as such. */
    private static String ipv6(byte[] address) {
        ByteBuffer buffer = ByteBuffer.wrap(address);
        int[] groups = new int[8];
        for (int i = 0; i < 8; i++) {
            groups[i] = buffer.getShort() & 0xFFFF;
        }
        int zeros = -1;
        int length = 1; // A single zero group stays
        for (int i = 0; i < 8; i++) {
            int end = i;
            while (end < 8 && groups[end] == 0) {
                end++;
            }
            if (end - i > length) {
                zeros = i;
                length = end - i;
            }
            i = Math.max(i, end);
        }
        boolean ipv4 = zeros == 0 && (length == 6 || length == 5 && groups[5] == 0xFFFF);
        StringBuilder text = new StringBuilder();
        for (int i = 0; i < 8; i++) {
            if (i == zeros) {
                text.append("::");
                i += length - 1;
                continue;
            }
            if (!text.isEmpty() && text.charAt(text.length() - 1) != ':') {
                text.append(':');
            }
            if (i == 6 && ipv4) {
                return text.append(ipv4(address, 12)).toString();
            }
            text.append(Integer.toHexString(groups[i]));
        }
        return text.toString();
    }

    private static String bits(ByteBuffer value) {
        int length = value.getInt();
        StringBuilder text = new StringBuilder(length);
        for (int i = 0; i < length; i++) {
            text.append((value.get(value.position() + i / 8) >> (7 - i % 8) & 1) == 0 ? '0' : '1');
        }
        return text.toString();
    }

    private static String multirange(ByteBuffer value, Decoder bound) {
        List<String> ranges = new ArrayList<>();
        for (int i = value.getInt(); i > 0; i--) {
            ranges.add(range(next(value), bound));
        }
        return "{" + String.join(",", ranges) + "}";
    }

    private static String range(ByteBuffer value, Decoder bound) {
        int flags = value.get();
        if ((flags & RANGE_EMPTY) != 0) {
            return "empty";
        }
        String lower = (flags & RANGE_LOWER_INFINITE) != 0 ? "" : quote(bound.decode(next(value)));
        String upper = (flags & RANGE_UPPER_INFINITE) != 0 ? "" : quote(bound.decode(next(value)));
        return ((flags & RANGE_LOWER_INCLUSIVE) != 0 ? "[" : "(") + lower + "," + upper
            + ((flags & RANGE_UPPER_INCLUSIVE) != 0 ? "]" : ")");
    }

    // Of the bounds above, only timestamps and dates before Christ contain a character that needs quotes: a space
    private static String quote(String bound) {
        return bound.indexOf(' ') < 0 ? bound : '"' + bound + '"';
    }

    /** The next value, which follows its length. */
    private static ByteBuffer next(ByteBuffer value) {
        int length = value.getInt();
        ByteBuffer result = value.slice(value.position(), length);
        value.position(value.position() + length);
        return result;
    }

    /** Digits in base 10,000, the first one worth 10,000 to the power of {@code weight}. */
    private static String numeric(ByteBuffer value) {
        int digits = value.getShort();
        int weight = value.getShort();
        int sign = value.getShort() & 0xFFFF;
        int scale = value.getShort();
        switch (sign) {
            case 0xC000:
                return "NaN";
            case 0xD000:
                return "Infinity";
            case 0xF000:
                return "-Infinity";
            default:
                break;
        }
        BigInteger number = BigInteger.ZERO;
        for (int i = 0; i < digits; i++) {
            number = number.multiply(BigInteger.valueOf(10_000)).add(BigInteger.valueOf(value.getShort()));
        }
        BigDecimal result = new BigDecimal(number, 4 * (digits - 1 - weight)).setScale(scale);
        return (sign == 0x4000 ? result.negate() : result).toPlainString();
    }

    private static String date(int day) {
        if (day == Integer.MAX_VALUE || day == Integer.MIN_VALUE) {
            return day > 0 ? "infinity" : "-infinity";
        }
        LocalDate date = LocalDate.ofEpochDay(EPOCH_DAY + day);
        return day(date) + era(date);
    }

    private static String timestamp(long micros, String zone) {
        if (micros == Long.MAX_VALUE || micros == Long.MIN_VALUE) {
            return micros > 0 ? "infinity" : "-infinity";
        }
        LocalDateTime timestamp = LocalDateTime.ofEpochSecond(EPOCH_SECOND + Math.floorDiv(micros, 1_000_000L), 0, ZoneOffset.UTC);
        LocalDate date = timestamp.toLocalDate();
        long time = timestamp.toLocalTime().toSecondOfDay() * 1_000_000L + Math.floorMod(micros, 1_000_000L);
        return day(date) + " " + time(time) + zone + era(date);
    }

    private static String day(LocalDate date) {
        return String.format(Locale.ROOT, "%04d-%02d-%02d", date.get(ChronoField.YEAR_OF_ERA), date.getMonthValue(), date.getDayOfMonth());
    }

    private static String era(LocalDate date) {
        return date.getEra() == IsoEra.BCE ? " BC" : "";
    }

    /** Not a LocalTime, because 24:00:00 is valid. */
    private static String time(long micros) {
        long seconds = micros / 1_000_000;
        String text = String.format(Locale.ROOT, "%02d:%02d:%02d", seconds / 3600, seconds / 60 % 60, seconds % 60);
        long fraction = micros % 1_000_000;
        return fraction == 0 ? text : text + String.format(Locale.ROOT, ".%06d", fraction).replaceFirst("0+$", "");
    }

    private static String offset(int seconds) {
        int absolute = Math.abs(seconds);
        String text = String.format(Locale.ROOT, "%s%02d", seconds < 0 ? "-" : "+", absolute / 3600);
        if (absolute % 3600 != 0) {
            text += String.format(Locale.ROOT, ":%02d", absolute / 60 % 60);
        }
        return absolute % 60 == 0 ? text : text + String.format(Locale.ROOT, ":%02d", absolute % 60);
    }

    /** True for money and arrays of it, which the driver returns as whole numbers without the number of decimals. */
    public static boolean isMoney(Field field) {
        String type = typeName(field);
        return MONEY.equals(type) || ("_" + MONEY).equals(type);
    }

    /** Applies the number of decimals to a money value or to each element of an array. */
    public static Object money(Object value, int scale) {
        if (value instanceof Long number) {
            return BigDecimal.valueOf(number, scale);
        } else if (value instanceof List<?> list) {
            List<Object> result = new ArrayList<>(list.size());
            list.forEach(item -> result.add(money(item, scale)));
            return result;
        }
        return value;
    }
}
