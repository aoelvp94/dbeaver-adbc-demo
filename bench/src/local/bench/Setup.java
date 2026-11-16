package local.bench;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;

public class Setup {
    public static void main(String[] args) throws Exception {
        Path dir = Path.of(args[0]);
        Files.createDirectories(dir);
        Path duck = dir.resolve("bench.duckdb");
        Path lite = dir.resolve("bench.sqlite");
        Files.deleteIfExists(duck);
        Files.deleteIfExists(lite);
        try (Connection c = DriverManager.getConnection("jdbc:duckdb:" + duck); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE narrow_1m AS SELECT i::BIGINT AS id, (i % 1000)::INTEGER AS a, i * 0.5::DOUBLE AS b, (i * 7)::BIGINT AS c FROM range(1000000) t(i)");
            String wide = "SELECT i::BIGINT AS id, (i % 100000)::INTEGER AS i32, (i / 3.0)::DOUBLE AS dbl, (i * 1.2345)::DECIMAL(18,4) AS dec, " +
                "'name_' || i AS s, md5(i::VARCHAR) AS s2, make_timestamp((1577836800000000 + i * 1000003)::BIGINT) AS ts, " +
                "to_timestamp((1577836800 + i)::DOUBLE) AS tstz, DATE '2000-01-01' + (i % 10000)::INTEGER AS dt, (i % 2 = 0) AS flag, " +
                "CASE WHEN i % 10 = 0 THEN NULL ELSE i END::BIGINT AS nullable_id FROM range(%d) t(i)";
            s.execute("CREATE TABLE wide_1m AS " + wide.replace("%d", "1000000"));
            s.execute("CREATE TABLE wide_100k AS " + wide.replace("%d", "100000"));
            s.execute("CREATE TABLE parity AS SELECT 1::TINYINT AS t8, 2::SMALLINT AS t16, 3::INTEGER AS t32, 4::BIGINT AS t64, 200::UTINYINT AS u8, " +
                "170141183460469231731687303715884105727::HUGEINT AS h128, 1.5::FLOAT AS f32, 2.25::DOUBLE AS f64, 12345.6789::DECIMAL(9,4) AS d9, " +
                "123456789012345678.123::DECIMAL(38,3) AS d38, 'héllo'::VARCHAR AS str, '\\xAA\\xBB'::BLOB AS bin, true AS bool, DATE '2026-11-16' AS dt, " +
                "TIME '13:45:30.123456' AS tm, TIMESTAMP '2026-11-16 13:45:30.123456' AS ts, TIMESTAMP_MS '2026-11-16 13:45:30.123' AS ts_ms, " +
                "TIMESTAMP_NS '2026-11-16 13:45:30.123456789' AS ts_ns, TIMESTAMPTZ '2026-11-16 13:45:30.123456+04' AS tstz, INTERVAL '1 day 2 hours' AS iv, " +
                "'5f2b1c3e-0000-4000-8000-000000000001'::UUID AS uuid, [1, 2, 3] AS lst, {'a': 1, 'b': 'x'} AS st, MAP {'k': 1} AS mp, " +
                "'x'::ENUM_X AS en, NULL::INTEGER AS null_int".replace("'x'::ENUM_X AS en, ", ""));
        }
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + lite); Statement s = c.createStatement()) {
            s.execute("PRAGMA journal_mode=OFF");
            s.execute("CREATE TABLE narrow_1m (id INTEGER, a INTEGER, b REAL, c INTEGER)");
            s.execute("WITH RECURSIVE r(i) AS (SELECT 0 UNION ALL SELECT i + 1 FROM r WHERE i < 999999) INSERT INTO narrow_1m SELECT i, i % 1000, i * 0.5, i * 7 FROM r");
            String cols = "(id INTEGER, i32 INTEGER, dbl REAL, dec REAL, s TEXT, s2 TEXT, ts TEXT, tstz TEXT, dt TEXT, flag INTEGER, nullable_id INTEGER)";
            String fill = "WITH RECURSIVE r(i) AS (SELECT 0 UNION ALL SELECT i + 1 FROM r WHERE i < %d) INSERT INTO %s SELECT i, i %% 100000, i / 3.0, round(i * 1.2345, 4), " +
                "'name_' || i, hex(randomblob(16)), strftime('%%Y-%%m-%%d %%H:%%M:%%f', '2020-01-01', '+' || i || ' seconds'), " +
                "strftime('%%Y-%%m-%%dT%%H:%%M:%%SZ', '2020-01-01', '+' || i || ' seconds'), date('2000-01-01', '+' || (i %% 10000) || ' days'), i %% 2 = 0, " +
                "CASE WHEN i %% 10 = 0 THEN NULL ELSE i END FROM r";
            s.execute("CREATE TABLE wide_1m " + cols);
            s.execute(fill.formatted(999999, "wide_1m"));
            s.execute("CREATE TABLE wide_100k " + cols);
            s.execute(fill.formatted(99999, "wide_100k"));
            s.execute("CREATE TABLE parity AS SELECT 4 AS i64, 2.25 AS f64, 'héllo' AS str, x'AABB' AS bin, '2026-11-16 13:45:30.123' AS ts_text, NULL AS null_col");
        }
        System.out.println("ok " + duck + " " + lite);
    }
}
