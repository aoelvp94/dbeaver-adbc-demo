package local.bench;

import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.*;
import org.apache.arrow.vector.types.TimeUnit;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.apache.arrow.vector.types.pojo.FieldType;
import org.jkiss.dbeaver.ext.adbc.arrow.ArrowValues;
import org.jkiss.dbeaver.ext.adbc.arrow.ClickHouseTypes;

import java.lang.management.ManagementFactory;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.IntConsumer;
import java.util.function.UnaryOperator;

/**
 * Processor time to convert one value of each type from Arrow to Java, without a database. Unlike {@link TypeSpeed} it hardly
 * depends on what else the computer does. Prints the best of many runs in nanoseconds. Usage: ConvertSpeed
 */
public class ConvertSpeed {
    static final int ROWS = 8192;
    static Object sink;

    public static void main(String[] args) {
        try (RootAllocator allocator = new RootAllocator()) {
            for (String type : new String[]{"bigint", "decimal 4 bytes", "decimal 8 bytes", "decimal 16 bytes", "text", "binary", "uuid", "date", "time", "timestamp",
                "timestamp UTC", "timestamp Buenos Aires", "timestamp New York", "ClickHouse DateTime New York"}) {
                try (FieldVector vector = vector(type, allocator)) {
                    UnaryOperator<Object> converter = ClickHouseTypes.converter(vector.getField());
                    double best = Double.MAX_VALUE;
                    for (int run = 0; run < 400; run++) {
                        long start = ManagementFactory.getThreadMXBean().getCurrentThreadCpuTime();
                        for (int i = 0; i < 5; i++) {
                            Object[] values = ArrowValues.readColumn(vector, 0, ROWS, null);
                            if (converter != null) for (int row = 0; row < ROWS; row++) values[row] = converter.apply(values[row]);
                            sink = values;
                        }
                        best = Math.min(best, (ManagementFactory.getThreadMXBean().getCurrentThreadCpuTime() - start) / 5.0 / ROWS);
                    }
                    System.out.printf(Locale.ROOT, "%-30s %6.1f ns%n", type, best);
                }
            }
        }
    }

    static FieldVector vector(String type, RootAllocator allocator) {
        Map<String, String> metadata = new HashMap<>();
        FieldVector v = switch (type) {
            case "bigint" -> new BigIntVector("v", allocator);
            case "decimal 4 bytes" -> new DecimalVector(field(new ArrowType.Decimal(9, 2, 32), metadata), allocator);
            case "decimal 8 bytes" -> new DecimalVector(field(new ArrowType.Decimal(18, 4, 64), metadata), allocator);
            case "decimal 16 bytes" -> new DecimalVector("v", allocator, 18, 4);
            case "text" -> new VarCharVector("v", allocator);
            case "binary" -> new VarBinaryVector("v", allocator);
            case "uuid" -> {
                metadata.put("ARROW:extension:name", "arrow.uuid");
                yield new FixedSizeBinaryVector(field(new ArrowType.FixedSizeBinary(16), metadata), allocator);
            }
            case "date" -> new DateDayVector("v", allocator);
            case "time" -> new TimeMicroVector("v", allocator);
            case "timestamp" -> new TimeStampMicroVector("v", allocator);
            case "ClickHouse DateTime New York" -> {
                metadata.put("clickhouse.type", "DateTime('America/New_York')");
                metadata.put("clickhouse.zone", "UTC");
                yield new UInt4Vector(field(new ArrowType.Int(32, false), metadata), allocator);
            }
            default -> new TimeStampMicroTZVector("v", allocator, switch (type) {
                case "timestamp Buenos Aires" -> "America/Argentina/Buenos_Aires";
                case "timestamp New York" -> "America/New_York";
                default -> "UTC";
            });
        };
        v.setInitialCapacity(ROWS);
        v.allocateNew();
        long second = 1577836800;
        IntConsumer set = switch (v) {
            case BigIntVector x -> i -> x.setSafe(i, i * 1000003L);
            case DecimalVector x when type.equals("decimal 16 bytes") -> i -> x.setSafe(i, BigDecimal.valueOf(i * 12345L, 4));
            case DecimalVector x -> i -> {
                BitVectorHelper.setBit(x.getValidityBuffer(), i);
                if (type.contains("4")) x.getDataBuffer().setInt(4L * i, i * 7);
                else x.getDataBuffer().setLong(8L * i, i * 12345L);
            };
            case VarCharVector x -> i -> x.setSafe(i, ("name_" + i).getBytes(StandardCharsets.UTF_8));
            case VarBinaryVector x -> i -> x.setSafe(i, ("0123456789abcdef" + i).getBytes(StandardCharsets.UTF_8));
            case FixedSizeBinaryVector x -> i -> x.setSafe(i, "0123456789abcdef".getBytes(StandardCharsets.UTF_8));
            case DateDayVector x -> i -> x.setSafe(i, i);
            case TimeMicroVector x -> i -> x.setSafe(i, i * 1000003L);
            case UInt4Vector x -> i -> x.setSafe(i, (int) (second + i * 3600L));
            case TimeStampVector x -> i -> x.setSafe(i, (second + i * 3600L) * 1000000 + i);
            default -> throw new IllegalStateException(type);
        };
        for (int i = 0; i < ROWS; i++) set.accept(i);
        v.setValueCount(ROWS);
        return v;
    }

    private static Field field(ArrowType type, Map<String, String> metadata) {
        return new Field("v", new FieldType(true, type, null, metadata), null);
    }
}
