# DBeaver ADBC prototype: benchmark

Local only. Box: 8 vCPU, 15 GB RAM, Linux x86_64, Temurin JDK 21.0.13. Generated 2026-11-16 14:18 (Asia/Tbilisi, UTC+4).
Every cell is the warm median of 5 measured rounds after 2 warmup rounds. Each engine/shape/mode combination runs in a fresh JVM (`-Xms2g -Xmx2g`). RSS is the process peak (`VmHWM`), so it includes native Arrow buffers and the engine. Raw data: `bench.json` (`bench.jsonl`).

Engines (same database file for both paths):
- DuckDB: JDBC `org.duckdb:duckdb_jdbc:2.0.0.1` vs ADBC `libduckdb.so` v2.0.0 (`duckdb_adbc_init` entrypoint)
- SQLite: JDBC `org.xerial:sqlite-jdbc:3.54.1.0` vs ADBC `adbc-driver-sqlite` 1.13.0 (`libadbc_driver_sqlite.so` from the PyPI wheel)
- Java ADBC: `adbc-driver-jni` 0.25.0, `arrow-vector` 19.0.0, `arrow-memory-unsafe`

Shapes (`SELECT * FROM <table>`):
- `narrow_1m`: 1M rows x 4 numeric columns (BIGINT, INTEGER, DOUBLE, BIGINT)
- `wide_1m`: 1M rows x 11 mixed columns (BIGINT, INTEGER, DOUBLE, DECIMAL(18,4), 2x VARCHAR, TIMESTAMP, TIMESTAMPTZ, DATE, BOOLEAN, nullable BIGINT with 10% NULLs). SQLite stores decimals as REAL and dates/timestamps as TEXT.
- `wide_100k`: the same 11 columns, 100k rows

Modes:
- (a) `jdbc`: row-by-row `ResultSet.next()` with typed getters chosen by JDBC type (getLong/getInt/getDouble/getBigDecimal/getString/getTimestamp/getDate/getBoolean), which is what DBeaver's JDBC value handlers do
- (b) `adbc-arrow`: ADBC through JNI, only `ArrowReader.loadNextBatch()` (zero-copy C Data import), no per-cell work
- (c) `adbc-rows`: (b) plus converting each cell to a Java object (`Object[]` per row) with the plugin's `ArrowValues` readers
- (c') `adbc-dbeaver`: the real plugin code path: `AdbcDataSource` → `AdbcSession` → `AdbcStatement` → `AdbcResultSet.nextRow()` + `DBDValueHandler.fetchValueObject()`, which is what the results grid calls

Rows are streamed and not retained, so heap and RSS show streaming cost, not a grid holding 1M rows.

### duckdb

| shape | (a) JDBC row-by-row | (b) ADBC Arrow batches | (c) ADBC + Object[] rows | (c') ADBC via plugin DBCResultSet | (c')/(a) speedup |
|---|---|---|---|---|---|
| narrow_1m | 51 ms · RSS 504 MB | 16 ms · RSS 306 MB | 82 ms · RSS 578 MB | 96 ms · RSS 601 MB | 0.53x |
| wide_1m | 997 ms · RSS 1539 MB | 85 ms · RSS 348 MB | 294 ms · RSS 1492 MB | 300 ms · RSS 1496 MB | 3.33x |
| wide_100k | 149 ms · RSS 724 MB | 16 ms · RSS 271 MB | 41 ms · RSS 352 MB | 40 ms · RSS 369 MB | 3.67x |

### sqlite

| shape | (a) JDBC row-by-row | (b) ADBC Arrow batches | (c) ADBC + Object[] rows | (c') ADBC via plugin DBCResultSet | (c')/(a) speedup |
|---|---|---|---|---|---|
| narrow_1m | 524 ms · RSS 293 MB | 222 ms · RSS 222 MB | 284 ms · RSS 549 MB | 287 ms · RSS 569 MB | 1.82x |
| wide_1m | 2178 ms · RSS 1326 MB | 729 ms · RSS 233 MB | 906 ms · RSS 1362 MB | 943 ms · RSS 1365 MB | 2.31x |
| wide_100k | 247 ms · RSS 441 MB | 78 ms · RSS 177 MB | 100 ms · RSS 299 MB | 102 ms · RSS 322 MB | 2.43x |

## Reading the numbers

- On wide, mixed-type results, the plugin path (c') beats JDBC by 3.3x to 3.7x on DuckDB and 2.3x to 2.4x on SQLite. At 1M wide rows that is 997 → 300 ms on DuckDB and 2178 → 943 ms on SQLite.
- Raw Arrow (b) is 3x (narrow) to 12x (wide) faster than JDBC on DuckDB and keeps RSS at about 350 MB instead of 1.5 GB. This is the ceiling for anything that doesn't need Java objects per cell: data export, Arrow/Parquet transfer, aggregation panels.
- The exception is DuckDB `narrow_1m`: JDBC takes 51 ms and the plugin takes 96 ms. DuckDB's JDBC 2.x already fetches vectorized chunks, and for 4 primitive columns, boxing every cell in the per-cell reader lambdas costs more than JDBC's getters. Typed, column-at-a-time accessors (no boxing into `Object` until the grid asks) would remove that gap.
- The grid wrapper adds almost nothing: (c') vs (c) is -1% to +17%, and at most +14 ms on the 1M narrow case.
- Heap peaks in the 1M modes are inflated by `-Xms2g` (the young gen fills before GC). Compare RSS rather than heap.

## macOS arm64 (Apple M4)

Apple M4, 10 cores, 24 GB, macOS (Darwin 27.2.0), Temurin JDK 21.0.13. Generated 2026-12-23 12:41 (UTC-3). Same harness, data generator, driver versions and JVM flags as the Linux run, with `libduckdb.dylib` v2.0.0 and the macOS arm64 `adbc-driver-sqlite` 1.13.0 wheel. Every cell is the warm median of **9** measured rounds after 2 warmup rounds (Linux: 5). RSS is the process peak from `/usr/bin/time -l` (maximum resident set size), the macOS counterpart of `VmHWM`. Raw data: `results/macos-arm64/bench.json`; load samples: `results/macos-arm64/load.log`.

**The machine was not idle.** A Docker Desktop VM, Spotlight indexing and other apps kept the 1-minute load average between 7.8 and 18.5 (median 12.3) on 10 cores during the run, with about a third of memory free and macOS compressing memory. Read these numbers as indicative: the per-cell modes on 1M wide rows are the most affected (interquartile spread up to about ±20%), and an earlier, discarded attempt that overlapped another benchmark run measured the DuckDB `wide_1m` plugin path at 326 ms instead of 685 ms.

### duckdb

| shape | (a) JDBC row-by-row | (b) ADBC Arrow batches | (c) ADBC + Object[] rows | (c') ADBC via plugin DBCResultSet | (c')/(a) speedup |
|---|---|---|---|---|---|
| narrow_1m | 65 ms · RSS 640 MB | 27 ms · RSS 193 MB | 110 ms · RSS 603 MB | 101 ms · RSS 610 MB | 0.64x |
| wide_1m | 2306 ms · RSS 846 MB | 80 ms · RSS 262 MB | 754 ms · RSS 720 MB | 685 ms · RSS 658 MB | 3.37x |
| wide_100k | 172 ms · RSS 574 MB | 9 ms · RSS 187 MB | 36 ms · RSS 597 MB | 32 ms · RSS 658 MB | 5.38x |

### sqlite

| shape | (a) JDBC row-by-row | (b) ADBC Arrow batches | (c) ADBC + Object[] rows | (c') ADBC via plugin DBCResultSet | (c')/(a) speedup |
|---|---|---|---|---|---|
| narrow_1m | 411 ms · RSS 285 MB | 190 ms · RSS 160 MB | 248 ms · RSS 442 MB | 250 ms · RSS 444 MB | 1.64x |
| wide_1m | 3515 ms · RSS 480 MB | 689 ms · RSS 160 MB | 1163 ms · RSS 634 MB | 1152 ms · RSS 714 MB | 3.05x |
| wide_100k | 294 ms · RSS 416 MB | 70 ms · RSS 168 MB | 89 ms · RSS 600 MB | 131 ms · RSS 326 MB | 2.24x |

What carries over from Linux:

- The direction of every result is the same. On wide, mixed-type results the plugin path (c') beats JDBC by 3.4x to 5.4x on DuckDB and 2.2x to 3.1x on SQLite (Linux: 3.3x–3.7x and 2.3x–2.4x).
- DuckDB `narrow_1m` is still the exception: JDBC 65 ms vs plugin 101 ms (0.64x; Linux 0.53x).
- Raw Arrow (b) is the most stable mode and is as fast as or faster than on Linux: 80 ms for DuckDB `wide_1m` (Linux 85 ms) and 9 ms for `wide_100k` (Linux 16 ms). It stays at about 160–260 MB RSS where JDBC uses 480–850 MB.
- JDBC on 1M wide rows is much slower here (DuckDB 2306 vs 997 ms, SQLite 3515 vs 2178 ms), as are the per-cell ADBC modes. Both allocate a Java object per cell, so they are the modes most exposed to the background load and memory pressure; this run cannot separate that from platform differences.
- RSS is not directly comparable across the two platforms (different allocators and measurement sources). Within this run, ADBC Arrow batches use 2x–4x less peak memory than JDBC on every shape.

## Reproduce

```
cd bench
./fetch-native.sh                       # native ADBC drivers for this OS/arch into native/
./build.sh <dbeaver plugins dir>        # compiles the harness into out/, writes cp-final.txt
java -cp "out:$(cat cp-final.txt)" local.bench.Setup data   # data/bench.duckdb, data/bench.sqlite
./run_bench.sh            # WARMUP=2 ROUNDS=5 by default, writes bench.jsonl
uv run --no-project python report.py   # writes bench.json + table.md
```
`build.sh` needs JDK 21 (`JAVA_HOME`) and Maven (`mvn`, or `MVN=/path/to/mvn`). `<dbeaver plugins dir>` is the `plugins/` folder of a DBeaver CE build with the ADBC plugin installed (`DBeaver.app/Contents/Eclipse/plugins` on macOS).

For another platform, keep the Linux results and write to a separate folder:

```
WARMUP=2 ROUNDS=9 OUT=results/macos-arm64/bench.jsonl ./run_bench.sh
python3 report.py results/macos-arm64
```

## Type parity (JDBC as DBeaver reads it vs ADBC plugin values)

Values are compared after normalizing the Java class, for example `java.sql.Timestamp` vs `LocalDateTime`, or `BigDecimal` scale. Full output is in `parity-duckdb.json` and `parity-sqlite.json`.

#### duckdb · `parity` (JDBC rows 1, ADBC rows 1)

| column | JDBC type | Arrow type → plugin type | JDBC Java class | ADBC Java class | mismatched rows | first diff |
|---|---|---|---|---|---|---|
| t8 | TINYINT/TINYINT | Int(8, true) -> TINYINT/NUMERIC | Short | Byte | 0 |  |
| t16 | SMALLINT/SMALLINT | Int(16, true) -> SMALLINT/NUMERIC | Short | Short | 0 |  |
| t32 | INTEGER/INTEGER | Int(32, true) -> INTEGER/NUMERIC | Integer | Integer | 0 |  |
| t64 | BIGINT/BIGINT | Int(64, true) -> BIGINT/NUMERIC | Long | Long | 0 |  |
| u8 | UTINYINT/SMALLINT | Int(8, false) -> UTINYINT/NUMERIC | Short | Short | 0 |  |
| h128 | HUGEINT/OTHER | Decimal(38, 0, 128) -> DECIMAL(38,0)/NUMERIC | BigInteger | BigDecimal | 0 |  |
| f32 | FLOAT/FLOAT | FloatingPoint(SINGLE) -> FLOAT/NUMERIC | Double | Float | 0 |  |
| f64 | DOUBLE/DOUBLE | FloatingPoint(DOUBLE) -> DOUBLE/NUMERIC | Double | Double | 0 |  |
| d9 | DECIMAL(9,4)/DECIMAL | Decimal(9, 4, 128) -> DECIMAL(9,4)/NUMERIC | BigDecimal | BigDecimal | 0 |  |
| d38 | DECIMAL(38,3)/DECIMAL | Decimal(38, 3, 128) -> DECIMAL(38,3)/NUMERIC | BigDecimal | BigDecimal | 0 |  |
| str | VARCHAR/VARCHAR | Utf8 -> VARCHAR/STRING | String | String | 0 |  |
| bin | BLOB/BLOB | Binary -> BLOB/BINARY | [B | [B | 0 |  |
| bool | BOOLEAN/BOOLEAN | Bool -> BOOLEAN/BOOLEAN | Boolean | Boolean | 0 |  |
| dt | DATE/DATE | Date(DAY) -> DATE/DATETIME | sql.Date | LocalDate | 0 |  |
| tm | TIME/TIME | Time(MICROSECOND, 64) -> TIME/DATETIME | sql.Time | LocalTime | 1 | row 0: jdbc=13:45:30 adbc=13:45:30.123456 |
| ts | TIMESTAMP/TIMESTAMP | Timestamp(MICROSECOND, null) -> TIMESTAMP/DATETIME | sql.Timestamp | LocalDateTime | 0 |  |
| ts_ms | TIMESTAMP_MS/TIMESTAMP | Timestamp(MILLISECOND, null) -> TIMESTAMP/DATETIME | sql.Timestamp | LocalDateTime | 0 |  |
| ts_ns | TIMESTAMP_NS/TIMESTAMP | Timestamp(NANOSECOND, null) -> TIMESTAMP/DATETIME | sql.Timestamp | LocalDateTime | 0 |  |
| tstz | TIMESTAMP WITH TIME ZONE/TIMESTAMP_WITH_TIMEZONE | Timestamp(MICROSECOND, Asia/Tbilisi) -> TIMESTAMP WITH TIME ZONE/DATETIME | OffsetDateTime | OffsetDateTime | 0 |  |
| iv | INTERVAL/OTHER | Interval(MONTH_DAY_NANO) -> INTERVAL/STRING | String | arrow.PeriodDuration | 1 | row 0: jdbc=1 day 02:00:00 adbc=P1D PT2H |
| uuid | UUID/OTHER | Utf8 -> VARCHAR/STRING | UUID | String | 0 |  |
| lst | INTEGER[]/ARRAY | List -> LIST/ARRAY | duckdb.DuckDBArray | ArrayList | 0 |  |
| st | STRUCT(a INTEGER, b VARCHAR)/STRUCT | Struct -> STRUCT/STRUCT | duckdb.DuckDBStruct | LinkedHashMap | 0 |  |
| mp | MAP(VARCHAR, INTEGER)/OTHER | Map(false) -> MAP/OBJECT | LinkedHashMap | LinkedHashMap | 0 |  |
| null_int | INTEGER/INTEGER | Int(32, true) -> INTEGER/NUMERIC | – | – | 0 |  |

#### duckdb · `wide_100k` (JDBC rows 100000, ADBC rows 100000)

| column | JDBC type | Arrow type → plugin type | JDBC Java class | ADBC Java class | mismatched rows | first diff |
|---|---|---|---|---|---|---|
| id | BIGINT/BIGINT | Int(64, true) -> BIGINT/NUMERIC | Long | Long | 0 |  |
| i32 | INTEGER/INTEGER | Int(32, true) -> INTEGER/NUMERIC | Integer | Integer | 0 |  |
| dbl | DOUBLE/DOUBLE | FloatingPoint(DOUBLE) -> DOUBLE/NUMERIC | Double | Double | 0 |  |
| dec | DECIMAL(18,4)/DECIMAL | Decimal(18, 4, 128) -> DECIMAL(18,4)/NUMERIC | BigDecimal | BigDecimal | 0 |  |
| s | VARCHAR/VARCHAR | Utf8 -> VARCHAR/STRING | String | String | 0 |  |
| s2 | VARCHAR/VARCHAR | Utf8 -> VARCHAR/STRING | String | String | 0 |  |
| ts | TIMESTAMP/TIMESTAMP | Timestamp(MICROSECOND, null) -> TIMESTAMP/DATETIME | sql.Timestamp | LocalDateTime | 0 |  |
| tstz | TIMESTAMP WITH TIME ZONE/TIMESTAMP_WITH_TIMEZONE | Timestamp(MICROSECOND, Asia/Tbilisi) -> TIMESTAMP WITH TIME ZONE/DATETIME | OffsetDateTime | OffsetDateTime | 0 |  |
| dt | DATE/DATE | Date(DAY) -> DATE/DATETIME | sql.Date | LocalDate | 0 |  |
| flag | BOOLEAN/BOOLEAN | Bool -> BOOLEAN/BOOLEAN | Boolean | Boolean | 0 |  |
| nullable_id | BIGINT/BIGINT | Int(64, true) -> BIGINT/NUMERIC | Long | Long | 0 |  |

#### sqlite · `parity` (JDBC rows 1, ADBC rows 1)

| column | JDBC type | Arrow type → plugin type | JDBC Java class | ADBC Java class | mismatched rows | first diff |
|---|---|---|---|---|---|---|
| i64 | INTEGER/INTEGER | Int(64, true) -> BIGINT/NUMERIC | Integer | Long | 0 |  |
| f64 | FLOAT/FLOAT | FloatingPoint(DOUBLE) -> DOUBLE/NUMERIC | Double | Double | 0 |  |
| str | TEXT/VARCHAR | Utf8 -> VARCHAR/STRING | String | String | 0 |  |
| bin | BLOB/BLOB | Binary -> BLOB/BINARY | [B | [B | 0 |  |
| ts_text | TEXT/VARCHAR | Utf8 -> VARCHAR/STRING | String | String | 0 |  |
| null_col | NUMERIC/NUMERIC | Int(64, true) -> BIGINT/NUMERIC | – | – | 0 |  |

#### sqlite · `wide_100k` (JDBC rows 100000, ADBC rows 100000)

| column | JDBC type | Arrow type → plugin type | JDBC Java class | ADBC Java class | mismatched rows | first diff |
|---|---|---|---|---|---|---|
| id | INTEGER/INTEGER | Int(64, true) -> BIGINT/NUMERIC | Integer | Long | 0 |  |
| i32 | INTEGER/INTEGER | Int(64, true) -> BIGINT/NUMERIC | Integer | Long | 0 |  |
| dbl | REAL/REAL | FloatingPoint(DOUBLE) -> DOUBLE/NUMERIC | Double | Double | 0 |  |
| dec | REAL/REAL | FloatingPoint(DOUBLE) -> DOUBLE/NUMERIC | Double | Double | 0 |  |
| s | TEXT/VARCHAR | Utf8 -> VARCHAR/STRING | String | String | 0 |  |
| s2 | TEXT/VARCHAR | Utf8 -> VARCHAR/STRING | String | String | 0 |  |
| ts | TEXT/VARCHAR | Utf8 -> VARCHAR/STRING | String | String | 0 |  |
| tstz | TEXT/VARCHAR | Utf8 -> VARCHAR/STRING | String | String | 0 |  |
| dt | TEXT/VARCHAR | Utf8 -> VARCHAR/STRING | String | String | 0 |  |
| flag | INTEGER/INTEGER | Int(64, true) -> BIGINT/NUMERIC | Integer | Long | 0 |  |
| nullable_id | INTEGER/INTEGER | Int(64, true) -> BIGINT/NUMERIC | Integer | Long | 0 |  |
