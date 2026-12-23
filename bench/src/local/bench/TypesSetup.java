package local.bench;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.List;

/**
 * Usage: TypesSetup dataDir. Adds type-coverage tables (prefix t_) to data/bench.duckdb and data/bench.sqlite,
 * after Setup has created them. Each table is (id, v): one type per table, edge values and a NULL, so a type
 * that a driver cannot export fails on its own. t_nulls is a multi-batch table for the batch reader.
 */
public class TypesSetup {

    record T(String name, String type, List<String> values) {
    }

    // DuckDB: one table per type. Values are SQL literals; NULL is always added as the last row.
    static final List<T> DUCKDB = List.of(
        new T("tinyint", "TINYINT", List.of("-128", "127", "0")),
        new T("smallint", "SMALLINT", List.of("-32768", "32767", "0")),
        new T("integer", "INTEGER", List.of("-2147483648", "2147483647", "0")),
        new T("bigint", "BIGINT", List.of("-9223372036854775808", "9223372036854775807", "0")),
        new T("utinyint", "UTINYINT", List.of("0", "255")),
        new T("usmallint", "USMALLINT", List.of("0", "65535")),
        new T("uinteger", "UINTEGER", List.of("0", "4294967295")),
        new T("ubigint", "UBIGINT", List.of("0", "18446744073709551615")),
        new T("hugeint", "HUGEINT", List.of("-170141183460469231731687303715884105728", "170141183460469231731687303715884105727", "99999999999999999999999999999999999999", "0")),
        new T("uhugeint", "UHUGEINT", List.of("0", "340282366920938463463374607431768211455")),
        new T("float", "FLOAT", List.of("'NaN'", "'Infinity'", "'-Infinity'", "-0.0", "1.4e-45", "3.4028235e38", "0.1")),
        new T("double", "DOUBLE", List.of("'NaN'", "'Infinity'", "'-Infinity'", "-0.0", "4.9e-324", "1.7976931348623157e308", "0.1")),
        new T("decimal_4_2", "DECIMAL(4,2)", List.of("-99.99", "99.99", "0.01")),
        new T("decimal_18_6", "DECIMAL(18,6)", List.of("-999999999999.999999", "999999999999.999999", "0.000001")),
        new T("decimal_38_10", "DECIMAL(38,10)", List.of("-9999999999999999999999999999.9999999999", "9999999999999999999999999999.9999999999", "0.0000000001")),
        new T("varchar", "VARCHAR", List.of("''", "'héllo wörld'", "'🦆 duck'", "'line1\nline2'", "repeat('x', 100000)", "'tab\there'")),
        new T("blob", "BLOB", List.of("''::BLOB", "'\\x00\\xFF\\x7F'::BLOB", "'abc'::BLOB")),
        new T("boolean", "BOOLEAN", List.of("true", "false")),
        new T("date", "DATE", List.of("'0001-01-01'", "'9999-12-31'", "'1970-01-01'", "'1969-12-31'", "'2024-02-29'")),
        new T("date_infinity", "DATE", List.of("'infinity'", "'-infinity'")),
        new T("time", "TIME", List.of("'00:00:00'", "'23:59:59.999999'", "'12:34:56.000001'")),
        new T("time_24", "TIME", List.of("'24:00:00'")),
        new T("timetz", "TIMETZ", List.of("'13:45:30+05:30'", "'00:00:00-12:00'")),
        new T("timestamp", "TIMESTAMP", List.of("'0001-01-01 00:00:00'", "'9999-12-31 23:59:59.999999'", "'1970-01-01 00:00:00'", "'1969-12-31 23:59:59.999999'")),
        new T("timestamp_infinity", "TIMESTAMP", List.of("'infinity'", "'-infinity'")),
        new T("timestamp_s", "TIMESTAMP_S", List.of("'1970-01-01 00:00:01'", "'2026-11-16 13:45:30'")),
        new T("timestamp_ms", "TIMESTAMP_MS", List.of("'2026-11-16 13:45:30.123'", "'1900-01-01 00:00:00.001'")),
        new T("timestamp_ns", "TIMESTAMP_NS", List.of("'2026-11-16 13:45:30.123456789'", "'1677-09-22 00:00:00'", "'2262-04-11 23:47:16.854775'")),
        new T("timestamptz", "TIMESTAMPTZ", List.of("'2026-11-16 13:45:30.123456+00'", "'2026-03-29 01:30:00+01'", "'1970-01-01 00:00:00+00'")),
        new T("interval", "INTERVAL", List.of("INTERVAL '1 year 2 months 3 days 04:05:06.789'", "INTERVAL '-1 day'", "INTERVAL '0 seconds'")),
        new T("uuid", "UUID", List.of("'00000000-0000-0000-0000-000000000000'", "'ffffffff-ffff-ffff-ffff-ffffffffffff'", "'5f2b1c3e-0000-4000-8000-000000000001'")),
        new T("enum", "ENUM('red', 'green', 'blue')", List.of("'red'", "'blue'", "'green'")),
        new T("json", "JSON", List.of("'{\"a\": 1, \"b\": [true, null]}'", "'[]'", "'\"text\"'")),
        new T("bit", "BIT", List.of("'0101'", "'1'", "'11110000111100001'")),
        new T("list", "INTEGER[]", List.of("[1, 2, 3]", "[]", "[NULL, 1]")),
        new T("array", "INTEGER[3]", List.of("[1, 2, 3]", "[NULL, 0, -1]")),
        new T("list_varchar", "VARCHAR[]", List.of("['a', 'b']", "['', NULL]")),
        new T("struct", "STRUCT(a INTEGER, b VARCHAR)", List.of("{'a': 1, 'b': 'x'}", "{'a': NULL, 'b': NULL}")),
        new T("map", "MAP(VARCHAR, INTEGER)", List.of("MAP {'k': 1, 'j': 2}", "MAP {}")),
        new T("union", "UNION(num INTEGER, str VARCHAR)", List.of("union_value(num := 1)", "union_value(str := 'x')")),
        new T("nested", "STRUCT(a INTEGER[], b MAP(VARCHAR, STRUCT(x DOUBLE)))", List.of("{'a': [1, 2], 'b': MAP {'k': {'x': 1.5}}}")),
        new T("list_map", "MAP(VARCHAR, INTEGER)[]", List.of("[MAP {'k': 1}, MAP {}]", "[NULL]")),
        new T("list_struct", "STRUCT(a INTEGER, b VARCHAR)[]", List.of("[{'a': 1, 'b': NULL}, NULL]", "[]")),
        new T("struct_enum", "STRUCT(e ENUM('red', 'green', 'blue'))", List.of("{'e': 'blue'}", "{'e': NULL}")),
        new T("list_enum", "ENUM('red', 'green', 'blue')[]", List.of("['green', NULL, 'red']", "[]")),
        new T("bignum", "BIGNUM", List.of("'123456789012345678901234567890123456789012345678901234567890'", "'-1'"))
    );

    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]);
        try (Connection c = DriverManager.getConnection("jdbc:duckdb:" + dir.resolve("bench.duckdb"))) {
            for (T t : DUCKDB) {
                String table = "t_" + t.name();
                StringBuilder values = new StringBuilder();
                for (int i = 0; i < t.values().size(); i++) {
                    values.append(i == 0 ? "" : ", ").append("(").append(i + 1).append(", ").append(t.values().get(i)).append(")");
                }
                values.append(", (").append(t.values().size() + 1).append(", NULL)");
                // DuckDB JDBC closes a statement after an error, so each table gets its own
                try (Statement s = c.createStatement()) {
                    s.execute("DROP TABLE IF EXISTS " + table);
                    s.execute("CREATE TABLE " + table + " (id INTEGER, v " + t.type() + ")");
                    s.execute("INSERT INTO " + table + " VALUES " + values);
                } catch (Exception e) {
                    System.out.println("duckdb skip " + table + ": " + e.getMessage().lines().findFirst().orElse(""));
                }
            }
            // Fixed-width columns with NULLs on and around the 2048-row batch boundaries, an all-NULL and a no-NULL column.
            try (Statement s = c.createStatement()) {
            s.execute("DROP TABLE IF EXISTS t_nulls");
            s.execute("CREATE TABLE t_nulls AS SELECT i AS id, " +
                "CASE WHEN i % 7 = 0 OR i IN (2047, 2048, 4095, 4096, 4999) THEN NULL ELSE (i % 256 - 128)::TINYINT END AS i8, " +
                "CASE WHEN i % 5 = 0 OR i IN (2047, 2048) THEN NULL ELSE (i * 7 % 65536 - 32768)::SMALLINT END AS i16, " +
                "CASE WHEN i % 3 = 0 THEN NULL ELSE (i * 104729)::INTEGER END AS i32, " +
                "CASE WHEN i % 2 = 0 THEN NULL ELSE i::BIGINT * 1844674407370955 END AS i64, " +
                "CASE WHEN i % 11 = 0 THEN NULL ELSE (i / 7.0)::FLOAT END AS f32, " +
                "CASE WHEN i % 13 = 0 THEN NULL ELSE i / 3.0 END AS f64, " +
                "NULL::BIGINT AS all_null, i::BIGINT AS no_null FROM range(5000) t(i)");
            }
        }
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dir.resolve("bench.sqlite")); Statement s = c.createStatement()) {
            for (String sql : List.of(
                "DROP TABLE IF EXISTS t_int_edges",
                "CREATE TABLE t_int_edges (id INTEGER, v INTEGER)",
                "INSERT INTO t_int_edges VALUES (1, 9223372036854775807), (2, -9223372036854775808), (3, 0), (4, NULL)",
                "DROP TABLE IF EXISTS t_real_edges",
                "CREATE TABLE t_real_edges (id INTEGER, v REAL)",
                "INSERT INTO t_real_edges VALUES (1, 9e999), (2, -9e999), (3, -0.0), (4, 4.9e-324), (5, 0.1), (6, NULL)",
                "DROP TABLE IF EXISTS t_text",
                "CREATE TABLE t_text (id INTEGER, v TEXT)",
                "INSERT INTO t_text VALUES (1, ''), (2, 'héllo'), (3, '🦆'), (4, 'a' || char(10) || 'b'), (5, NULL)",
                "DROP TABLE IF EXISTS t_blob",
                "CREATE TABLE t_blob (id INTEGER, v BLOB)",
                "INSERT INTO t_blob VALUES (1, x''), (2, x'00FF7F'), (3, NULL)",
                // Declared types that SQLite stores with NUMERIC/TEXT affinity
                "DROP TABLE IF EXISTS t_declared",
                "CREATE TABLE t_declared (id INTEGER, b BOOLEAN, d DATE, ts DATETIME, dec DECIMAL(10,2), vc VARCHAR(5))",
                "INSERT INTO t_declared VALUES (1, 1, '2026-11-16', '2026-11-16 13:45:30', 12.34, 'abcdefgh'), (2, 0, NULL, NULL, 10, ''), (3, NULL, NULL, NULL, NULL, NULL)",
                // Dynamic typing: one column holding integers, then reals, text and blobs in later rows
                "DROP TABLE IF EXISTS t_mixed_small",
                "CREATE TABLE t_mixed_small (id INTEGER, v)",
                "INSERT INTO t_mixed_small VALUES (1, 1), (2, 2.5), (3, 'three'), (4, x'04'), (5, NULL)",
                "DROP TABLE IF EXISTS t_mixed_late",
                "CREATE TABLE t_mixed_late (id INTEGER, v)",
                "WITH RECURSIVE r(i) AS (SELECT 1 UNION ALL SELECT i + 1 FROM r WHERE i < 3000) " +
                    "INSERT INTO t_mixed_late SELECT i, CASE WHEN i = 2500 THEN 'text at row 2500' WHEN i = 2600 THEN 1.5 ELSE i END FROM r",
                "DROP TABLE IF EXISTS t_nulls",
                "CREATE TABLE t_nulls (id INTEGER, i64 INTEGER, f64 REAL, all_null INTEGER, no_null INTEGER)",
                "WITH RECURSIVE r(i) AS (SELECT 0 UNION ALL SELECT i + 1 FROM r WHERE i < 4999) " +
                    "INSERT INTO t_nulls SELECT i, CASE WHEN i % 2 = 0 OR i IN (1023, 1024, 2047, 2048) THEN NULL ELSE i * 1844674407370955 END, " +
                    "CASE WHEN i % 13 = 0 THEN NULL ELSE i / 3.0 END, NULL, i FROM r")) {
                s.execute(sql);
            }
        }
        System.out.println("ok");
    }
}
