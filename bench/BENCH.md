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
- (a) `jdbc`: row-by-row `ResultSet.next()` with typed getters chosen by JDBC type (getLong/getInt/getDouble/getBigDecimal/getString/getTimestamp/getDate/getBoolean). DBeaver's own handlers are close to this but not the same: for SQLite they call `getObject` and keep dates as text. On `wide_1m` with Java 25 both ways take the same time (1506 and 1503 ms)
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

These tables were measured with Java 21. DBeaver 26.3.1 ships Java 25, where the advantage on SQLite is smaller: see [Java 25](#java-25-as-in-dbeaver-2631).

- On wide, mixed-type results, the plugin path (c') beats JDBC by 3.3x to 3.7x on DuckDB and 2.3x to 2.4x on SQLite. At 1M wide rows that is 997 → 300 ms on DuckDB and 2178 → 943 ms on SQLite.
- Raw Arrow (b) is 3x (narrow) to 12x (wide) faster than JDBC on DuckDB and keeps RSS at about 350 MB instead of 1.5 GB. This is the ceiling for anything that doesn't need Java objects per cell: data export, Arrow/Parquet transfer, aggregation panels.
- The exception is DuckDB `narrow_1m`: JDBC takes 51 ms and the plugin takes 96 ms. DuckDB's JDBC 2.x already fetches vectorized chunks, and for 4 primitive columns, boxing every cell in the per-cell reader lambdas costs more than JDBC's getters. Typed, column-at-a-time accessors (no boxing into `Object` until the grid asks) would remove that gap. The plugin now converts each batch column in one pass; see [Batch-wise column conversion](#batch-wise-column-conversion).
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

## Java 25, as in DBeaver 26.3.1

DBeaver 26.3.1 runs on Java 25; the tables above use Java 21. Measured on 2026-12-28 on the same Mac, with the Java that DBeaver ships and the current plugin (it converts columns in batches). Median in ms of 9 rounds for `wide_1m` (PostgreSQL: 7) and 15 for `narrow_1m`. The PostgreSQL rows are from 2026-12-29, when the plugin [read all rows through `COPY`](#all-rows-through-copy); before, it was 0.8x and 1.1x:

| database | shape | JDBC | plugin, published driver | speedup |
|---|---|---|---|---|
| DuckDB | wide_1m | 1370 | 194 | 7.0x |
| DuckDB | narrow_1m | 37 | 33 | 1.1x |
| SQLite | wide_1m | 1600 | 1066 | 1.5x |
| SQLite | narrow_1m | 221 | 200 | 1.1x |
| PostgreSQL | wide_1m | 1183 | 881 | 1.3x |
| PostgreSQL | narrow_1m | 328 | 171 | 1.9x |

Why the plugin is not always faster:

- **SQLite, Java version.** JDBC is much faster on Java 25 than on Java 21, and the plugin stays about the same. With both versions in turns, JDBC took 3166 and 3830 ms on Java 21, and 1807 and 1904 ms on Java 25. The plugin took 1208 and 1395 ms, and 1251 and 1019 ms.
- **SQLite and PostgreSQL, published drivers.** This makes them slower than they could be. The ADBC code in the macOS arm64 SQLite wheel is compiled without optimization, like [the PostgreSQL one](#the-driver-in-the-wheel-is-not-optimized). SQLite itself, inside the same library, is optimized. A build of the driver without optimization is as slow as the published one; with `-O2` the driver alone needs about 30% less time.
- **Few numeric columns.** There is little to gain: DuckDB's JDBC driver already reads in blocks, and 1M rows take under 40 ms either way.

The same comparison with drivers compiled with `-O2` from the `apache-arrow-adbc-25` source. JDBC was measured again in the same runs:

| database | shape | JDBC | plugin, `-O2` driver | speedup |
|---|---|---|---|---|
| SQLite | wide_1m | 1457 | 754 | 1.9x |
| SQLite | narrow_1m | 225 | 179 | 1.3x |
| PostgreSQL | wide_1m | 1035 | 444 | 2.3x |
| PostgreSQL | narrow_1m | 466 | 197 | 2.4x |

These times are for reading the data, without drawing DBeaver's results grid. In the DBeaver 26.3.1 window, reading `wide_100k` took 0.233 s with JDBC and 0.098 s with the plugin on DuckDB, and 0.151 s and 0.126 s on SQLite (second run of each, one measurement). Drawing 100,000 rows takes much longer than that with either.

Raw output: `results/macos-arm64/java25.txt`, and `postgres-copy.txt` for PostgreSQL.

## Batch-wise column conversion

The Linux and macOS tables above were measured with the original per-cell reader, where `AdbcResultSet.getAttributeValue()` called one reader lambda per cell. Each call checked for null, then Arrow's `get()` checked again and bounds-checked the buffer read.

`AdbcResultSet` now converts a column of the current batch the first time one of its values is read (`ArrowValues.readColumn`). BIGINT, INTEGER, SMALLINT, TINYINT, DOUBLE and FLOAT columns are read straight from the Arrow data buffer after one capacity check per batch. Nulls come from the validity bitmap, and only when the vector has any. Other types use the existing readers. DuckDB returns 2048-row batches, so at most one batch of converted values is held at a time. Type parity (`Parity`) is identical to the per-cell reader on both engines.

The machine was busier than in the macOS run above, and a separate-JVM run of `run_bench.sh` during this change was unusable: unchanged JDBC times moved by up to 4x. So old and new were compared with `local.bench.Interleaved`, which runs every mode in the same JVM in a rotating order each round, so all modes see the same load. The 1-minute load average was about 10–24. Rounds: 15 (`wide_1m`: 7) after 3 unmeasured warmup rounds. Raw output: `results/macos-arm64/interleaved.txt`.

25th percentile per mode (ms; min in brackets). "Per-cell" is the old reader approach (Bench mode c); "plugin" is the new `AdbcResultSet` path through `DBDValueHandler.fetchValueObject()` (mode c'):

| engine | shape | JDBC | per-cell (old) | plugin (new) |
|---|---|---|---|---|
| duckdb | narrow_1m | 66.8 (59.5) | 77.4 (74.5) | 71.2 (59.2) |
| duckdb | wide_100k | 159.3 (157.1) | 32.7 (30.9) | 30.8 (24.4) |
| duckdb | wide_1m | 1587.5 (1560.5) | 348.2 (318.2) | 316.1 (304.1) |
| sqlite | narrow_1m | 421.2 (415.0) | 281.1 (245.2) | 253.2 (231.2) |
| sqlite | wide_100k | 313.5 (302.5) | 103.6 (96.1) | 108.9 (92.6) |
| sqlite | wide_1m | 2716.5 (2584.9) | 1035.3 (1002.8) | 1020.8 (1005.8) |

- DuckDB `narrow_1m`: the plugin path is now level with JDBC (59.2 vs 59.5 ms best case, 71 vs 67 ms p25; medians 86.5 vs 84.0 ms). Before, it was 0.53x (Linux) and 0.64x (macOS).
- Numeric-heavy shapes gain about 5–10% (DuckDB `wide_1m` 348 → 316 ms, SQLite `narrow_1m` 281 → 253 ms). Wide results are dominated by strings, decimals and timestamps, which still use the per-cell readers, so they do not change beyond noise.
- These are relative numbers from a loaded machine. The full tables above have not been re-run with the new reader, on Linux or macOS.

Reproduce (from `bench/`, after `build.sh`):

```
java -Xms2g -Xmx2g --add-opens=java.base/java.nio=ALL-UNNAMED --enable-native-access=ALL-UNNAMED \
  -cp "out:$(cat cp-final.txt)" local.bench.Interleaved duckdb narrow_1m 15
```

### Text, decimal, boolean, date and timestamp columns

These types are now read straight from the Arrow data buffer too. The text of a batch is copied once instead of value by value, a decimal that fits in 64 bits needs no `BigInteger`, and a timestamp no `Instant`. Time zones other than UTC, and all other types, use the per-cell readers as before.

`local.bench.Interleaved` on an Apple M4 with Java 25, two runs each, 25th percentile in ms. Raw output: `results/macos-arm64/direct-reads.txt`.

| engine | shape | JDBC | before | after |
|---|---|---|---|---|
| duckdb | wide_1m | 1277–1508 | 173, 175 | 126, 127 |
| duckdb | wide_100k | 130–139 | 19.4, 18.7 | 13.4, 13.1 |
| duckdb | narrow_1m | 28–30 | 25.8, 24.6 | 25.1, 26.9 |
| sqlite | wide_100k | 125–131 | 76.1, 76.3 | 73.7, 76.2 |

- DuckDB reads wide results in about 27–30% less time. `narrow_1m` has only numbers, which were read this way already.
- SQLite and PostgreSQL do not change beyond noise: most of the time is spent in the driver and the server.
- The values are the same as those of the per-cell readers, compared on DuckDB, SQLite, PostgreSQL and MySQL, and the `Parity` reports are identical.

## PostgreSQL

These numbers are from before the plugin used `COPY`; see [All rows through COPY](#all-rows-through-copy) for the current ones.

Measured on 2026-12-25 on the same Mac as above, with a local PostgreSQL 15.17 server (default settings), `adbc-driver-postgresql` 1.13.0 and pgjdbc 42.7.14. The tables have the same columns as the DuckDB ones. `local.bench.PostgresBench` runs all modes in one JVM in a rotating order, like `Interleaved`. Rounds: 15 (`wide_1m`: 7) after 3 unmeasured warmup rounds.

Reading all rows, 25th percentile in ms (min in brackets):

| shape | JDBC | plugin | plugin speedup | driver's `COPY` streaming (not used by the plugin) |
|---|---|---|---|---|
| narrow_1m | 516.9 (468.5) | 546.1 (477.9) | 0.95x | 332.5 (278.8) |
| wide_100k | 137.4 (115.0) | 203.6 (166.7) | 0.67x | 141.0 (119.4) |
| wide_1m | 2531.7 (1985.0) | 3233.0 (3213.3) | 0.78x | 1928.6 (1647.9) |

The first 200 rows, as DBeaver's results grid asks for them (JDBC: `setMaxRows`; plugin: `LIMIT` around the query):

| shape | JDBC | plugin |
|---|---|---|
| narrow_1m | 1.1 (0.7) | 1.9 (1.2) |
| wide_100k | 0.9 (0.6) | 2.1 (1.5) |
| wide_1m | 2.3 (1.8) | 4.2 (2.9) |

- With this driver, ADBC does not beat JDBC, unlike on DuckDB and SQLite. Reading all rows is level on numeric columns and slower on mixed ones. The main cause is how the driver was compiled, see below.
- `COPY` streaming is faster than the plugin's mode on every shape, but overlapping results on the shared connection break it or mix their rows, so the plugin turns it off. The driver then loads the whole result into memory before the first row. pgjdbc, as used here, does the same.
- Opening a table takes a few milliseconds either way, whatever its size.
- **The machine was busy**: the 1-minute load average was 22 to 35 on 10 cores. A second run right after was slower in every mode but gave the same picture (plugin speedup 1.01x, 0.80x and 0.71x). Compare the columns, not these times with the other tables on this page. The server ran on the same machine, so there is no network time.

### The driver in the wheel is not optimized

The driver's own code in the macOS arm64 wheel is compiled without optimization: one-line helper functions are still separate calls in the machine code. The release script [`python_util.sh`](https://github.com/apache/arrow-adbc/blob/apache-arrow-adbc-25/ci/scripts/python_util.sh) sets `CMAKE_BUILD_TYPE` but does not pass it to CMake. `numeric` columns suffer most: the driver spent 446 ms of CPU time converting 1M of them to text, against 57 to 91 ms for the other column types.

The same version compiled from the `apache-arrow-adbc-25` source, with all drivers and JDBC in one JVM in a rotating order (7 rounds after 2 warmup rounds), 25th percentile in ms:

| shape | JDBC | plugin, wheel | plugin, own `-O0` | plugin, own `-O3` | speedup over JDBC with `-O3` | `COPY` streaming with `-O3` (not used by the plugin) |
|---|---|---|---|---|---|---|
| narrow_1m | 271.1 | 294.4 | 302.0 | 221.6 | 1.22x | 180.9 |
| wide_100k | 94.2 | 127.0 | 127.6 | 70.9 | 1.33x | 60.2 |
| wide_1m | 999.6 | 1354.0 | 1372.3 | 930.2 | 1.07x | 606.1 |

- The own `-O0` build is as slow as the wheel, so the difference comes from the optimization, not from building it here.
- The wheel and the `-O3` build returned the same values for `wide_100k`, and `local.bench.Postgres` passes with the `-O3` build.
- The machine was quieter than in the runs above (load average 8 to 19), so compare within this table only.
- Only the macOS arm64 wheel was checked. The Linux wheels are built by the same script.
- To repeat the `-O3` column, compile the driver with optimization and pass that library to `PostgresBench`.

Raw output of all runs: `results/macos-arm64/postgres.txt`.

Reproduce (from `bench/`, after `build.sh`). `setup` replaces the tables `narrow_1m`, `wide_1m` and `wide_100k`, so use a scratch database:

```
pg() {
  java -Xms2g -Xmx2g --add-opens=java.base/java.nio=ALL-UNNAMED --enable-native-access=ALL-UNNAMED \
    -cp "out:$(cat cp-final.txt)" local.bench.PostgresBench /path/to/libadbc_driver_postgresql.so \
    postgresql://user@localhost:5432/scratch "jdbc:postgresql://localhost:5432/scratch?user=user" "$@"
}
pg setup
pg narrow_1m 15
```

### Converting 8192 rows at a time

The numbers above are from before this change. Without `COPY` streaming, the driver returns the whole result as one batch. The plugin used to convert a column of the whole batch at once, which kept all values of the result in memory together and made the garbage collector copy them. It now converts 8192 rows at a time.

Reading all rows through the plugin with the `-O3` driver, before and after, in ms (median of the runs' medians):

| shape | before | after | garbage collection per read, before | after |
|---|---|---|---|---|
| narrow_1m (2 runs each, 5 rounds) | 263 | 202 | 22 | 0.4 |
| wide_1m (6 runs each, 7 rounds) | 1001 | 881 | 146 to 220 | 1 to 4 |

Each run is its own JVM, and the before and after runs alternate. The machine was busy and the runs vary: the medians for `wide_1m` were 938 to 1343 ms before and 791 to 1251 ms after. An earlier pair of `wide_1m` runs each way was too noisy to show a difference (966 and 1916 ms before, 1224 and 1022 ms after). DuckDB and SQLite did not change measurably.

### All rows through COPY

The plugin now reads a result with `COPY` if DBeaver asks for all rows, in blocks of about 1 MB. Measured on 2026-12-29 with the Java 25 of DBeaver 26.3.1. Reading 1M rows, median in ms (7 rounds for `wide_1m`, 15 for `narrow_1m`):

| driver | shape | JDBC | plugin | speedup |
|---|---|---|---|---|
| published | wide_1m | 1183 | 881 | 1.3x |
| published | narrow_1m | 328 | 171 | 1.9x |
| own `-O2` | wide_1m | 1035 | 444 | 2.3x |
| own `-O2` | narrow_1m | 466 | 197 | 2.4x |

The plugin before and after, `wide_1m`, two runs each:

| driver | | all rows | first row | peak memory (RSS) |
|---|---|---|---|---|
| published | before | 1342, 1155 ms | 1230, 1022 ms | 939, 932 MB |
| published | after | 894, 964 ms | 5, 5 ms | 244, 266 MB |
| own `-O2` | before | 717, 660 ms | 548, 545 ms | 1043, 1056 MB |
| own `-O2` | after | 424, 435 ms | 4, 4 ms | 266, 267 MB |

Over a network the speed of the connection decides. `wide_100k` through a relay with a round trip of 40 ms, published driver:

| speed | | all rows | first row |
|---|---|---|---|
| 200 Mbit/s | JDBC | 877 ms | 800 ms |
| 200 Mbit/s | plugin before | 768 ms | 747 ms |
| 200 Mbit/s | plugin after | 766 ms | 180 ms |
| 1000 Mbit/s | JDBC | 299 ms | 210 ms |
| 1000 Mbit/s | plugin before | 273 ms | 254 ms |
| 1000 Mbit/s | plugin after | 269 ms | 155 ms |

JDBC reads the whole result before the first row here, which is its default outside a transaction. Raw output: `results/macos-arm64/postgres-copy.txt`.

## Snowflake

`local.bench.SnowflakeBench` on 2026-12-30, on the Apple M4 with Java 25, over a home internet connection to a trial account with an X-Small warehouse. JDBC 4.4.2, both drivers with their default settings, interleaved in one JVM, with Snowflake's result cache off. Median (minimum) of 7 rounds after one warmup round:

| Query | JDBC | Plugin |
|---|---|---|
| `TPCH_SF1.ORDERS`, all 1.5M rows × 9 columns | 6.3 s (5.9) | 4.4 s (3.7) |
| `wide_1m`, all 1M rows × 11 columns | 4.4 s (4.0) | 4.1 s (3.9) |
| `TPCH_SF1.ORDERS`, first 200 rows | 0.16 s (0.15) | 0.34 s (0.16) |
| `wide_1m`, first 200 rows | 0.17 s (0.16) | 0.45 s (0.20) |

Both drivers returned the same values in both tables. Between 1.1 and 2.4 s of the time for all rows passes before the first row arrives, with either driver; the plugin can only speed up the rest. The network adds noise: single rounds took up to 11 s with JDBC and 8.8 s with the plugin.

For the first 200 rows JDBC is faster. Before the plugin set `ROWS_PER_RESULTSET`, it took 1.2 s for `ORDERS` and 2.5 s for `wide_1m`, because Snowflake computed the whole result. Setting it takes one more request, of about 0.1 s, when the limit changes. Here it changes before every one of these queries, because they alternate with queries for all rows.

## BigQuery

`local.bench.BigQueryBench` on 2026-12-30, on the Apple M4 with Java 25, over a home internet connection to a sandbox project. Google's JDBC driver 1.13.1, interleaved with the plugin in one JVM, without the query cache. `wide_1m` has 1M rows × 11 columns. Median (minimum) of 5 rounds after one warmup round:

| Query | JDBC | Plugin |
|---|---|---|
| `wide_1m`, all rows | 15.2 s (14.6) | 9.6 s (8.9) |
| `wide_1m`, first 200 rows | 10.0 s (9.8) | 0.49 s (0.46) |

JDBC had `EnableHighThroughputAPI=1`. With its default settings it had read only 200,000 rows after 58 s.

The first 200 rows are faster because the plugin adds `LIMIT`. This measures the JDBC driver with `setMaxRows(200)`; whether DBeaver adds a limit of its own over JDBC was not checked. With the limit in the query there is no difference. Median (minimum), one driver after the other:

| Query | JDBC | Plugin |
|---|---|---|
| `SELECT 1`, 8 times | 0.33 s (0.29) | 0.53 s (0.46) |
| `wide_1m` with `LIMIT 200`, 7 times | 0.45 s (0.42) | 0.46 s (0.42) |

Both drivers returned the same values in `wide_1m` and in the public table `samples.shakespeare` (164,656 rows).

## MySQL, MariaDB, ClickHouse, Trino, Spark and Flight SQL

1M rows of 11 mixed columns, all read, measured on 2026-12-30 with `local.bench.TypeSpeed`: JDBC, the driver alone (Arrow batches, nothing converted) and the plugin take turns in one JVM (Java 25). Median of 5 rounds in ms, minimum in brackets. The databases ran in Docker on the same Mac, one at a time, except Databricks (a serverless warehouse of the Free Edition) and Redshift (serverless, 4 RPU). Differences of less than about 10% mean nothing.

| database | JDBC | ADBC driver alone | plugin | speedup |
|---|---|---|---|---|
| Spark 4.0 | about 28,000, see below | 726 (679) | 860 (801) | about 30x |
| PostgreSQL 17 | 1239 (1114) | 703 (668) | 795 (780) | 1.6x |
| Flight SQL (GizmoSQL) | 654 (526) | 427 (407) | 450 (442) | 1.5x |
| ClickHouse 26.12, on this computer | 563 (543) | 1176 (1167) | 433 (412) | 1.3x |
| MySQL 8.4 | 1935 (1782) | 1591 (1526) | 1616 (1585) | 1.2x |
| MariaDB 11.4 | 1678 (1526) | 1484 (1470) | 1605 (1533) | 1.0x |
| Trino 484 | 2411 (2321) | 2411 (2294) | 2381 (2281) | 1.0x |
| DataFusion 0.30 | no official driver | 3 (3) | 124 (107) | |
| SQL Server 2022, measured on 2027-01-01 | 1223 (1125) | 1571 (1464) | 1279 (1241) | 1.0x |
| Databricks, over the internet | 7615 (6332) | 9261 (8234) | 8518 (8336) | 0.9x |
| Redshift, over the internet, 200,000 rows | 7073 (6857) | 7213 (5296) | 5638 (5222) | 1.3x, within the noise |

JDBC drivers: PostgreSQL 42.7.14, MySQL 26.10.0, MariaDB 4.0.0, ClickHouse 0.11.3, Trino 484, Flight SQL 20.0.0 the Hive driver 2.3.10 that comes with Spark, Databricks 3.5.0, Redshift 2.3.1 and SQL Server 13.6.3, with their default settings. ADBC drivers: the versions in `scripts/drivers.json`. Raw output: `results/macos-arm64/all-engines.txt`.

- **ClickHouse** compresses its answers over HTTP with one thread. The server takes 1.2 s for this result with compression and 0.4 s without. If the address is `localhost`, `127.0.0.1` or `[::1]`, the plugin turns compression off, but the "driver alone" column does not. Through a proxy that limits the speed, the driver alone took:

  | network | compressed (71 MB) | not compressed (112 MB) |
  |---|---|---|
  | same computer | 1172 ms | 396 ms |
  | 1 Gbit/s | 1174 ms | 897 ms |
  | 200 Mbit/s | 2846 ms | 4484 ms |

  So for other servers compression stays on, where the plugin was slower than JDBC before this change (0.5x on this computer). Text that repeats a lot also loses without compression: 200,000 texts of 512 characters took 325 ms instead of 1639 ms if random, and 344 ms instead of 136 ms if each one repeats the same 32 characters.
- **Trino** has the same problem: read with a script, the server takes 2.6 s with gzip and 0.9 s without. The driver does not let the plugin change it.
- **MySQL and MariaDB** send rows, and the driver builds the Arrow columns. MySQL's own client reads this table in 0.7 s and the ADBC driver in 1.5 s. Batches of 8192 rows instead of 1000 save 7 to 10%. The plugin does not use them, because the driver has no limit in bytes and a batch of large BLOBs would take 8 times the memory.
- **Spark**: the JDBC driver took 8.3 s for 300,000 rows of this table, so about 28 s for 1M. It ran inside the container, because through Docker's network on the Mac it was 5 times slower. The number of rows per request and the authentication made no difference. ADBC uses Spark Connect, which sends Arrow, through Docker's network.
- **SQL Server** is about as fast as with JDBC. In four runs the plugin took 1251 to 1304 ms and JDBC 1034 to 1426 ms, 0.8x to 1.1x; the table has one of them. Before two changes, the plugin took 1834 to 1974 ms:
  - The driver needs 238 ms for 300,000 values of `DECIMAL(18,4)` and JDBC 79 ms, and `DECIMAL(38,10)` and `MONEY` are alike. When a query reads all rows, the plugin has the server send the bytes of those values (`EXEC ... WITH RESULT SETS`) and makes the numbers itself. That takes 122 ms instead of 235. A query with one decimal among 15 columns gains nothing.
  - The driver asks for network packets of 4 KB, and the plugin for 16 KB. The driver alone took 1490 ms instead of 1709.

  The "driver alone" column has the larger packets, but not the first change. Converting several columns at a time on more threads gave 5 to 10%, within the noise, so the plugin does not do it. The server's image is for x86 and ran emulated, and the computer was busy, so the ratios say more than the times.
- **Databricks and Redshift**: most of the time is the network, and it varies: the driver alone was slower than the plugin, which cannot be. So these two show no gain, and Databricks may be a little slower. A test next to the servers would say more.
- **DataFusion** runs in the same process and hands over its columns without a copy. So the 124 ms are the plugin's own cost for 11M values.

### Processor time per value

`local.bench.ConvertSpeed` converts columns of 8192 values in memory, without a database, and counts processor time, so other work on the computer hardly matters. Best of 400 runs; two runs before and after more types were read straight from the Arrow buffer:

| type | before | after |
|---|---|---|
| decimal of 4 bytes | 3.8, 3.9 ns | 2.0, 2.0 ns |
| decimal of 8 bytes | 3.9, 3.9 ns | 2.3, 2.3 ns |
| binary | 9.2, 7.3 ns | 3.7, 4.0 ns |
| UUID | 12.5, 11.5 ns | 6.0, 6.2 ns |
| time | 9.2, 6.5 ns | 3.4, 3.4 ns |
| timestamp, New York | 21.7, 19.1 ns | 11.6, 11.0 ns |
| timestamp, Buenos Aires | 18.1, 16.4 ns | 12.0, 11.2 ns |
| timestamp, UTC | 9.6, 9.6 ns | 11.7, 11.1 ns |

Integers, text, dates and 16-byte decimals did not change (2 to 6 ns). At these speeds, all 11M values of the table above take around 0.1 s, as DataFusion shows. The rest is the driver and the server, so faster conversion hardly changes the totals.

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

## Type coverage

`local.bench.TypesSetup` adds 47 DuckDB and 8 SQLite tables (prefix `t_`) with one type or edge case each: minimum and maximum values, NaN and infinities, empty and 100,000-character strings, dates from year 1 to 9999, nested types, and NULLs on and around the 2048-row batch boundaries. `Parity` compares all of them, plus offset/limit windows that cross batch boundaries. Results (macOS arm64, `TZ=UTC`): `results/macos-arm64/parity-types-duckdb.json` and `parity-types-sqlite.json`.

These tests found plugin bugs, now fixed:

- `TIME '24:00:00'` failed the whole result set. It now reads as `LocalTime.MAX` (`23:59:59.999999999`). DuckDB JDBC still throws on it.
- DuckDB `ENUM` showed the dictionary index (`0`) instead of the value (`red`), both as a column and inside `STRUCT` or `LIST`.
- NULL fields were missing from `STRUCT` values: `{}` instead of `{a=null, b=null}`.
- A `MAP` inside another nested type showed as a list of key/value entries.

Remaining differences on DuckDB:

| type | JDBC | ADBC plugin | cause |
|---|---|---|---|
| UHUGEINT, maximum value | 340282366920938463463374607431768211455 | **-1 (wrong)** | exported as signed `Decimal(38,0)`, with nothing marking it unsigned |
| TIMETZ | 13:45:30+05:30 | 13:45:30 (offset lost) | exported as `Time` without an offset |
| BIT | false (getBoolean) | raw bytes `04f5` | exported as plain `Binary` |
| BIGNUM | the number | raw bytes | exported as opaque `Binary` |
| INTERVAL | 1 year 2 months 3 days 04:05:06.789 | P14M3D PT4H5M6.789S | same value, different text |
| TIME with fractional seconds | 23:59:59 | 23:59:59.999999 | `java.sql.Time` drops the fraction |
| DATE / TIMESTAMP `-infinity` | a year AD | a year BC | `java.sql` types lose the era; both sides show the extreme value, not "infinity" |

For the table editor, a schema-only lookup returns the index type of an `ENUM` column but no dictionary. The plugin shows such columns as `VARCHAR`, as in query results.

Remaining differences on SQLite:

- If a column's type changes in a later batch, the query fails with `Type mismatch in column 1: expected INT64 but got STRING/BINARY`. The driver fixes the column type from the first rows; the test table changes type at row 2500. JDBC reads it. In the DBeaver window there is no visible error: "Fetch All Data" stops at 2,048 of the 3,000 rows, and the error is only in the workspace's `.metadata/.log`.
- If the first rows already mix integers, reals, text and blobs, every value arrives as bytes, and the integer `1` as the text `1.000000e+00`.
- Declared `BOOLEAN` columns read as `0`/`1`, and `DATETIME` columns as their stored text.

Reproduce (from `bench/`, after `Setup`):

```
export TZ=UTC
java -cp "out:$(cat cp-final.txt)" local.bench.TypesSetup data
java --add-opens=java.base/java.nio=ALL-UNNAMED --enable-native-access=ALL-UNNAMED \
  -cp "out:$(cat cp-final.txt)" local.bench.Parity duckdb data native t_
```

## Concurrent use of one connection

The plugin has one ADBC connection per data source. DuckDB fails with `connection has an open result; drain or destroy it before starting a new query` when two threads start work on that connection at the same moment, for example a query and the SQL editor's background metadata lookup, or two SQL editors. An open or partly fetched result alone does not cause it. SQLite is not affected.

The plugin now uses the connection from one thread at a time, to start queries, fetch each batch of rows and read metadata. While DuckDB is computing the rows of a slow query, metadata and other queries on the same data source wait for it, and that wait can be cancelled.

DuckDB's cancel stops whatever is running on the connection. The plugin used to pass on every cancel, so cancelling a query that was waiting, or one with a partly fetched result, also stopped the query running in another SQL editor. It now interrupts the driver only if the cancelled query is the one that would stop.

That is not always the query that made the current call. Before DuckDB starts a query or reads metadata, it computes the rest of an open result, and closing an unread result computes all of it. In the SQL editor, the metadata lookup often starts before the first row of a slow query is fetched, so cancelling that query has to interrupt the metadata call. DuckDB then stops the slow query, and the metadata read goes on. A query cancelled while DuckDB computes another query's result ends only after that result, because DuckDB cannot stop one without the other.

The SQLite ADBC driver answers `NOT_IMPLEMENTED` to a cancel. A query that is still waiting for the connection can be cancelled, and reading rows stops at the next batch, but a running query goes on until it finishes. If it still runs one second after the cancel, the plugin shows a warning that says so. DBeaver also shows its own "Cancel operation timed out" in the editor.

`local.bench.Concurrency` covers these cases and exits with status 1 on a failure. On macOS arm64, about a third of the DuckDB rounds failed before the change and none after it.

```
java --add-opens=java.base/java.nio=ALL-UNNAMED --enable-native-access=ALL-UNNAMED \
  -cp "out:$(cat cp-final.txt)" local.bench.Concurrency duckdb data native
```

## Closing isolated contexts

DBeaver opens an "isolated" execution context for some jobs and closes it afterwards. The plugin used to hand out the data source itself, so closing the context closed the live connection. This happened with drivers that are not marked `embedded` (`adbc_custom`) when a SQL editor closed and after an export with "Use separate connections" ticked (off by default in the wizard). DBeaver's import code closed the connection in the same way when run outside the window with a stand-in writable table, but no import could reach that point: the plugin's tables are not writable, so DBeaver refuses the import first. `adbc_duckdb` and `adbc_sqlite` are marked `embedded`, so they were affected only if the global SQL editor preference was set to always use a separate connection.

An isolated context now ends without closing the connection. It still shares that connection, so it sees temporary tables and in-memory databases, but it is not a separate database session.

`local.bench.IsolatedContext` runs DBeaver's own `DatabaseTransferProducer` and the open/close cases, and exits with status 1 on a failure:

```
java --add-opens=java.base/java.nio=ALL-UNNAMED --enable-native-access=ALL-UNNAMED \
  -cp "out:$(cat cp-final.txt)" local.bench.IsolatedContext duckdb data native
```
