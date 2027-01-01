package local.bench;

import org.jkiss.dbeaver.ext.adbc.arrow.AdbcNativeConnection;
import org.jkiss.dbeaver.ext.adbc.model.AdbcDataSource;

import java.io.File;
import java.lang.reflect.Field;
import java.net.URL;
import java.net.URLClassLoader;
import java.sql.*;
import java.util.*;

/**
 * JDBC and the ADBC plugin, interleaved in one JVM, for a wide table and for each column type on its own.
 * Usage: TypeSpeed engine driverLibrary adbcUri jdbcJar|- jdbcClass jdbcUrl rounds [wide|types|setup]
 * SPEED_ROWS is the number of rows of the wide table, 1000000 if not set.
 * jdbcJar can be several files, separated as in a class path. With "-" there is no JDBC driver to compare with.
 * The user name and password can be in DBUSER and DBPASS. Replaces the tables speed_wide and speed_types.
 * "driver" reads the Arrow batches and converts nothing, so the rest of the plugin's time is the plugin's own work.
 */
public class TypeSpeed {
    static final int WIDE = Integer.parseInt(System.getenv().getOrDefault("SPEED_ROWS", "1000000")), TYPES = Math.min(300000, WIDE);

    /** @param create the start of CREATE TABLE ... AS, or SELECT * INTO ... FROM (, %1$s is the table, or null to query without a table; @param rows a source of %s rows with the column i from 0 */
    record Engine(String create, String rows, String[] wide, String[][] types) {
    }

    static final String[] DUCK_WIDE = {"i", "(i % 100000)::INTEGER", "i / 3.0::DOUBLE", "(i * 1.2345)::DECIMAL(18,4)", "'name_' || i", "md5(i::VARCHAR)",
        "TIMESTAMP '2020-01-01' + to_microseconds(i * 1000003)", "TIMESTAMPTZ '2020-01-01 00:00:00+00' + to_seconds(i)", "DATE '2000-01-01' + (i % 10000)::INTEGER",
        "i % 2 = 0", "CASE WHEN i % 10 = 0 THEN NULL ELSE i END"};
    static final String[][] DUCK_TYPES = {{"bigint", "i"}, {"utinyint", "(i%200)::UTINYINT"}, {"ubigint", "i::UBIGINT"}, {"hugeint", "i::HUGEINT"}, {"double", "i/3.0::DOUBLE"},
        {"decimal(18,4)", "(i*1.2345)::DECIMAL(18,4)"}, {"decimal(38,10)", "(i*1.2345)::DECIMAL(38,10)"}, {"decimal(38,10) long", "(i*12345678901234567.0)::DECIMAL(38,10)"}, {"boolean", "i%2=0"},
        {"varchar short", "'name_'||(i%1000)"}, {"varchar 32", "md5(i::VARCHAR)"}, {"varchar 500", "repeat(md5(i::VARCHAR),16)"}, {"blob", "md5(i::VARCHAR)::BLOB"},
        {"date", "DATE '2000-01-01'+(i%9999)::INTEGER"}, {"time", "TIME '00:00:00'+to_seconds(i%86400)"}, {"timestamp", "TIMESTAMP '2020-01-01'+to_microseconds(i*1000003)"},
        {"timestamptz", "TIMESTAMPTZ '2020-01-01 00:00:00+00'+to_seconds(i)"}, {"interval", "to_seconds(i)"}, {"uuid", "md5(i::VARCHAR)::UUID"},
        {"enum", "(CASE WHEN i%2=0 THEN 'yes' ELSE 'no' END)::ENUM('yes','no')"}, {"list", "[i,i+1,i+2]"}, {"struct", "{'a':i,'b':'x'||i}"}};
    static final String[] MYSQL_WIDE = {"i", "CAST(i % 100000 AS SIGNED)", "i / 3e0", "CAST(i * 1.2345 AS DECIMAL(18,4))", "CONCAT('name_', i)", "MD5(i)",
        "TIMESTAMP '2020-01-01 00:00:00' + INTERVAL i SECOND", "TIMESTAMP '2021-01-01 00:00:00.5' + INTERVAL i SECOND", "DATE '2000-01-01' + INTERVAL (i % 10000) DAY",
        "i % 2 = 0", "IF(i % 10 = 0, NULL, i)"};
    static final String[][] MYSQL_TYPES = {{"bigint", "i"}, {"double", "i/3e0"}, {"decimal(9,2)", "CAST(i%99999 AS DECIMAL(9,2))"}, {"decimal(18,4)", "CAST(i*1.2345 AS DECIMAL(18,4))"},
        {"decimal(38,10)", "CAST(i*1.2345 AS DECIMAL(38,10))"}, {"varchar short", "CONCAT('name_',i%1000)"}, {"varchar 32", "MD5(i)"}, {"varchar 500", "REPEAT(MD5(i),16)"},
        {"varbinary", "CAST(MD5(i) AS BINARY)"}, {"date", "DATE '2000-01-01'+INTERVAL (i%9999) DAY"}, {"datetime", "TIMESTAMP '2020-01-01 00:00:00'+INTERVAL i SECOND"},
        {"time", "SEC_TO_TIME(i%86400)"}, {"json", "JSON_OBJECT('a',i)"}};
    static final Engine MYSQL = new Engine("CREATE TABLE %s AS ", "(SELECT a.d+10*b.d+100*c.d+1000*e.d+10000*f.d+100000*g.d AS i FROM D a, D b, D c, D e, D f, D g) n WHERE i < %s"
        .replaceAll("\\bD\\b", "(SELECT 0 d UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9)"),
        MYSQL_WIDE, MYSQL_TYPES);
    static final String SPARK_ROWS = "(SELECT id AS i FROM range(%s))";
    static final String[] SPARK_WIDE = {"i", "CAST(i % 100000 AS INT)", "i / 3D", "CAST(i * 1.2345 AS DECIMAL(18,4))", "concat('name_', i)", "md5(CAST(i AS STRING))", "timestamp_micros(1577836800000000 + i * 1000003)",
                "timestamp_seconds(1577836800 + i)", "date_add(DATE '2000-01-01', CAST(i % 10000 AS INT))", "i % 2 = 0", "IF(i % 10 = 0, NULL, i)"};
    static final String[][] SPARK_TYPES = {{"bigint", "i"}, {"tinyint", "CAST(i%100 AS TINYINT)"}, {"double", "i/3D"}, {"decimal(18,4)", "CAST(i*1.2345 AS DECIMAL(18,4))"}, {"decimal(38,10)", "CAST(i AS DECIMAL(38,10))"},
                {"boolean", "i%2=0"}, {"string short", "concat('name_',i%1000)"}, {"string 32", "md5(CAST(i AS STRING))"}, {"string 512", "repeat(md5(CAST(i AS STRING)),16)"},
                {"binary", "unhex(md5(CAST(i AS STRING)))"}, {"date", "date_add(DATE '2000-01-01',CAST(i%9999 AS INT))"}, {"timestamp", "timestamp_seconds(1577836800+i)"},
                {"timestamp_ntz", "CAST(timestamp_seconds(1577836800+i) AS TIMESTAMP_NTZ)"}, {"array", "array(i,i+1,i+2)"}};
    static final String[] REDSHIFT_WIDE = {"i::bigint", "(i % 100000)::int", "i / 3.0::float8", "(i * 1.2345)::numeric(18,4)", "'name_' || i::varchar", "md5(i::varchar)", "dateadd(second, i::int, '2020-01-01 00:00:00.000003'::timestamp)",
        "'2020-01-01 00:00:00+00'::timestamptz + i * interval '1 second'", "dateadd(day, (i % 10000)::int, '2000-01-01'::date)::date", "i % 2 = 0", "CASE WHEN i % 10 = 0 THEN NULL ELSE i::bigint END"};
    static final String[][] REDSHIFT_TYPES = {{"bigint", "i::bigint"}, {"float8", "i/3.0::float8"}, {"numeric(18,4)", "(i*1.2345)::numeric(18,4)"}, {"numeric(38,10)", "i::numeric(38,10)"}, {"boolean", "i%2=0"},
        {"varchar short", "'name_'||(i%1000)::varchar"}, {"varchar 32", "md5(i::varchar)"}, {"varchar 512", "repeat(md5(i::varchar),16)"}, {"date", "dateadd(day,(i%9999)::int,'2000-01-01'::date)::date"},
        {"timestamp", "dateadd(second,i::int,'2020-01-01'::timestamp)"}, {"timestamptz", "'2020-01-01 00:00:00+00'::timestamptz+i*interval '1 second'"}};
    static final String[] MSSQL_WIDE = {"i", "CAST(i % 100000 AS INT)", "i / 3e0", "CAST(i * 1.2345 AS DECIMAL(18,4))", "CONCAT('name_', i)", "CONVERT(VARCHAR(32), HASHBYTES('MD5', CAST(i AS VARCHAR(20))), 2)",
        "DATEADD(SECOND, i, CAST('2020-01-01 00:00:00.000003' AS DATETIME2(6)))", "TODATETIMEOFFSET(DATEADD(SECOND, i, CAST('2020-01-01' AS DATETIME2(6))), '+00:00')",
        "DATEADD(DAY, i % 10000, CAST('2000-01-01' AS DATE))", "CAST(i % 2 AS BIT)", "IIF(i % 10 = 0, NULL, i)"};
    static final String[][] MSSQL_TYPES = {{"bigint", "i"}, {"float", "i/3e0"}, {"decimal(18,4)", "CAST(i*1.2345 AS DECIMAL(18,4))"}, {"decimal(38,10)", "CAST(i AS DECIMAL(38,10))"}, {"money", "CAST(i AS MONEY)"},
        {"bit", "CAST(i%2 AS BIT)"}, {"varchar short", "CONCAT('name_',i%1000)"}, {"varchar 32", "CONVERT(VARCHAR(32),HASHBYTES('MD5',CAST(i AS VARCHAR(20))),2)"},
        {"nvarchar 32", "CONVERT(NVARCHAR(32),HASHBYTES('MD5',CAST(i AS VARCHAR(20))),2)"}, {"varchar 512", "CAST(REPLICATE(CONVERT(VARCHAR(32),HASHBYTES('MD5',CAST(i AS VARCHAR(20))),2),16) AS VARCHAR(512))"},
        {"varbinary", "CAST(HASHBYTES('MD5',CAST(i AS VARCHAR(20))) AS VARBINARY(16))"}, {"date", "DATEADD(DAY,i%9999,CAST('2000-01-01' AS DATE))"}, {"time", "DATEADD(SECOND,i%86400,CAST('00:00' AS TIME(6)))"},
        {"datetime", "DATEADD(SECOND,i,CAST('2020-01-01' AS DATETIME))"}, {"datetime2(6)", "DATEADD(SECOND,i,CAST('2020-01-01' AS DATETIME2(6)))"},
        {"datetimeoffset", "TODATETIMEOFFSET(DATEADD(SECOND,i,CAST('2020-01-01' AS DATETIME2(6))),'+00:00')"}, {"uniqueidentifier", "CAST(HASHBYTES('MD5',CAST(i AS VARCHAR(20))) AS UNIQUEIDENTIFIER)"}};
    static final Map<String, Engine> ENGINES = new HashMap<>(Map.of(
        "postgresql", new Engine("CREATE TABLE %s AS ", "generate_series(0, %s - 1) t(i)",
            new String[]{"i::int8", "(i % 100000)::int4", "i / 3.0::float8", "(i * 1.2345)::numeric(18,4)", "'name_' || i", "md5(i::text)", "timestamp '2020-01-01' + i * interval '1.000003 s'",
                "timestamptz '2020-01-01 00:00+00' + i * interval '1 s'", "date '2000-01-01' + i % 10000", "i % 2 = 0", "CASE WHEN i % 10 = 0 THEN NULL ELSE i END"},
            new String[][]{{"int8", "i::int8"}, {"int4", "i"}, {"float8", "i/3.0::float8"}, {"numeric(18,4)", "(i*1.2345)::numeric(18,4)"}, {"numeric long", "(i*12345678901234567.12345)::numeric(38,10)"},
                {"money", "i::numeric::money"}, {"bool", "i%2=0"}, {"text short", "'name_'||(i%1000)"}, {"text 32", "md5(i::text)"}, {"text 500", "repeat(md5(i::text),16)"},
                {"bytea", "md5(i::text)::bytea"}, {"date", "date '2000-01-01'+(i%9999)"}, {"time", "time '00:00'+(i%86400)*interval '1 s'"}, {"timestamp", "timestamp '2020-01-01'+i*interval '1 s'"},
                {"timestamptz", "timestamptz '2020-01-01 00:00+00'+i*interval '1 s'"}, {"interval", "i*interval '1 s'"}, {"uuid", "md5(i::text)::uuid"}, {"json", "('{\"a\":'||i||'}')::json"},
                {"jsonb", "('{\"a\":'||i||'}')::jsonb"}, {"inet", "'10.0.0.1'::inet+(i%65000)"}, {"int4[]", "array[i,1,2]"}, {"text[]", "array['a'||i,'b']"}}),
        "mysql", MYSQL, "mariadb", MYSQL,
        "clickhouse", new Engine("CREATE TABLE %s ENGINE = MergeTree ORDER BY tuple() AS ", "(SELECT toInt64(number) AS i FROM numbers(%s))",
            new String[]{"i", "toInt32(i % 100000)", "i / 3", "toDecimal64(i * 1.2345, 4)", "concat('name_', toString(i))", "lower(hex(MD5(toString(i))))",
                "toDateTime64('2020-01-01 00:00:00', 6, 'UTC') + i", "toDateTime('2020-01-01 00:00:00', 'UTC') + i", "toDate32('2000-01-01') + i % 10000", "i % 2 = 0", "if(i % 10 = 0, NULL, i)"},
            new String[][]{{"Int64", "i"}, {"UInt8", "toUInt8(i%200)"}, {"UInt64", "toUInt64(i)"}, {"Int128", "toInt128(i)"}, {"Float64", "i/3"}, {"Decimal(18,4)", "toDecimal64(i*1.2345,4)"},
                {"Decimal(38,10)", "toDecimal128(i,10)"}, {"Bool", "toBool(i%2)"}, {"String short", "concat('name_',toString(i%1000))"}, {"String 32", "lower(hex(MD5(toString(i))))"},
                {"String 512", "repeat(lower(hex(MD5(toString(i)))),16)"}, {"Date", "toDate('2000-01-01')+i%9999"}, {"DateTime", "toDateTime('2020-01-01 00:00:00','UTC')+i"},
                {"DateTime64(6)", "toDateTime64('2020-01-01 00:00:00',6,'UTC')+i"}, {"DateTime New York", "toDateTime('2020-01-01 00:00:00','America/New_York')+i"}, {"UUID", "toUUID(UUIDNumToString(MD5(toString(i))))"},
                {"Enum8", "CAST(if(i%2=0,'yes','no'),'Enum8(\\'yes\\'=1,\\'no\\'=2)')"}, {"LowCardinality", "toLowCardinality(concat('n',toString(i%100)))"}, {"IPv4", "toIPv4(toUInt32(i))"}, {"Array", "[i,i+1,i+2]"}}),
        "trino", new Engine("CREATE TABLE %s AS ", "(SELECT a.n * 1000 + b.n AS i FROM UNNEST(sequence(0, %s / 1000 - 1)) a(n) CROSS JOIN UNNEST(sequence(0, 999)) b(n))",
            new String[]{"i", "CAST(i % 100000 AS INTEGER)", "i / 3e0", "CAST(i * DECIMAL '1.2345' AS DECIMAL(18,4))", "concat('name_', CAST(i AS VARCHAR))", "lower(to_hex(md5(to_utf8(CAST(i AS VARCHAR)))))",
                "date_add('second', i, TIMESTAMP '2020-01-01 00:00:00.000003')", "date_add('second', i, TIMESTAMP '2020-01-01 00:00:00.000 UTC')", "date_add('day', i % 10000, DATE '2000-01-01')",
                "i % 2 = 0", "IF(i % 10 = 0, NULL, i)"},
            new String[][]{{"bigint", "i"}, {"double", "i/3e0"}, {"decimal(18,4)", "CAST(i*DECIMAL '1.2345' AS DECIMAL(18,4))"}, {"decimal(38,10)", "CAST(i AS DECIMAL(38,10))"}, {"boolean", "i%2=0"},
                {"varchar short", "concat('name_',CAST(i%1000 AS VARCHAR))"}, {"varchar 32", "lower(to_hex(md5(to_utf8(CAST(i AS VARCHAR)))))"}, {"varbinary", "md5(to_utf8(CAST(i AS VARCHAR)))"},
                {"date", "date_add('day',i%9999,DATE '2000-01-01')"}, {"time", "date_add('second',i%86400,TIME '00:00:00')"}, {"timestamp(6)", "date_add('second',i,TIMESTAMP '2020-01-01 00:00:00.000003')"},
                {"timestamp tz", "date_add('second',i,TIMESTAMP '2020-01-01 00:00:00.000 UTC')"}, {"array", "ARRAY[i,i+1,i+2]"}}),
        "datafusion", new Engine("CREATE TABLE %s AS ", "(SELECT value AS i FROM generate_series(0, %s - 1))",
            new String[]{"i", "CAST(i % 100000 AS INT)", "i / 3e0", "CAST(i * 1.2345 AS DECIMAL(18,4))", "concat('name_', i)", "md5(CAST(i AS VARCHAR))", "to_timestamp_micros(1577836800000000 + i * 1000003)",
                "arrow_cast(to_timestamp_seconds(1577836800 + i), 'Timestamp(Microsecond, Some(\"UTC\"))')", "CAST(to_timestamp_seconds((i % 10000) * 86400) AS DATE)", "i % 2 = 0", "CASE WHEN i % 10 = 0 THEN NULL ELSE i END"},
            new String[][]{{"bigint", "i"}, {"double", "i/3e0"}, {"decimal(18,4)", "CAST(i*1.2345 AS DECIMAL(18,4))"}, {"decimal(38,10)", "CAST(i AS DECIMAL(38,10))"}, {"boolean", "i%2=0"},
                {"varchar short", "concat('name_',i%1000)"}, {"varchar 32", "md5(CAST(i AS VARCHAR))"}, {"varchar 512", "repeat(md5(CAST(i AS VARCHAR)),16)"}, {"date", "CAST(to_timestamp_seconds((i%9999)*86400) AS DATE)"},
                {"timestamp", "to_timestamp_micros(1577836800000000+i)"}, {"array", "make_array(i,i+1,i+2)"}}),
        "flightsql", new Engine("CREATE TABLE %s AS ", "range(%s) t(i)", DUCK_WIDE, DUCK_TYPES),
        "duckdb", new Engine("CREATE TABLE %s AS ", "range(%s) t(i)", DUCK_WIDE, DUCK_TYPES)));

    static {
        ENGINES.put("spark", new Engine("CREATE TABLE %s USING parquet AS ", SPARK_ROWS, SPARK_WIDE, SPARK_TYPES));
        ENGINES.put("mssql", new Engine("SELECT * INTO %s FROM (", "(SELECT value AS i FROM GENERATE_SERIES(CAST(0 AS BIGINT), CAST(%s - 1 AS BIGINT), CAST(1 AS BIGINT))) n", MSSQL_WIDE, MSSQL_TYPES));
        ENGINES.put("databricks", new Engine(null, SPARK_ROWS, SPARK_WIDE, SPARK_TYPES));
        ENGINES.put("redshift", new Engine("CREATE TABLE %s AS ", MYSQL.rows, REDSHIFT_WIDE, REDSHIFT_TYPES));
    }

    public static void main(String[] a) throws Exception {
        Engine e = ENGINES.get(a[0]);
        int rounds = Integer.parseInt(a[6]);
        String only = a.length > 7 ? a[7] : "";
        AdbcDataSource ds = DBeaverHarness.open(DBeaverHarness.params(a[1], null, a[0].equals("duckdb") ? "path" : "uri"), a[2]);
        // on its own: some JDBC drivers bring their own copy of Arrow
        ClassLoader own = TypeSpeed.class.getClassLoader();
        List<URL> jars = new ArrayList<>();
        for (String jar : a[3].split(File.pathSeparator)) jars.add(new File(jar).toURI().toURL());
        ClassLoader loader = new URLClassLoader(jars.toArray(new URL[0]), ClassLoader.getPlatformClassLoader()) {
            @Override
            protected Class<?> findClass(String name) throws ClassNotFoundException {
                return name.startsWith("org.slf4j.") ? own.loadClass(name) : super.findClass(name);
            }
        };
        Thread.currentThread().setContextClassLoader(loader);
        Properties login = new Properties();
        if (System.getenv("DBUSER") != null) login.put("user", System.getenv("DBUSER"));
        if (System.getenv("DBPASS") != null) login.put("password", System.getenv("DBPASS"));
        Connection jdbc = a[3].equals("-") ? null : ((Driver) loader.loadClass(a[4]).getConstructor().newInstance()).connect(a[5], login);
        if (e.create != null && !List.of("wide", "types").contains(only)) {
            create(ds, e, "speed_wide", WIDE, e.wide);
            create(ds, e, "speed_types", TYPES, columns(e));
            if (only.equals("setup")) System.exit(0);
        }
        Field f = AdbcDataSource.class.getDeclaredField("connection");
        f.setAccessible(true);
        AdbcNativeConnection connection = (AdbcNativeConnection) f.get(ds);
        System.out.printf("%-10s %-20s %8s %8s %8s %11s %8s%n", a[0], "ms, median (min)", "jdbc", "driver", "plugin", "conversion", "vs jdbc");
        if (!only.equals("types")) {
            measure(a[0], "wide_" + (WIDE == 1000000 ? "1m" : WIDE / 1000 + "k"), "SELECT * FROM " + source(e, "speed_wide", WIDE, e.wide), WIDE, 2, rounds, jdbc, connection, ds);
        }
        if (!only.equals("wide")) {
            for (int i = 0; i < e.types.length; i++) {
                measure(a[0], e.types[i][0], "SELECT c" + i + " FROM " + source(e, "speed_types", TYPES, columns(e)), TYPES, i == 0 ? 6 : 3, rounds, jdbc, connection, ds);
            }
        }
        System.exit(0);
    }

    static String[] columns(Engine e) {
        return Arrays.stream(e.types).map(t -> t[1]).toArray(String[]::new);
    }

    static String select(Engine e, int rows, String[] columns) {
        StringBuilder sql = new StringBuilder("SELECT ");
        for (int i = 0; i < columns.length; i++) sql.append(i > 0 ? ", " : "").append(columns[i]).append(" AS c").append(i);
        return sql + " FROM " + e.rows.formatted(rows);
    }

    static String source(Engine e, String table, int rows, String[] columns) {
        return e.create != null ? table : "(" + select(e, rows, columns) + ")";
    }

    static void create(AdbcDataSource ds, Engine e, String table, int rows, String[] columns) throws Exception {
        SnowflakeBench.run(ds, "DROP TABLE IF EXISTS " + table);
        SnowflakeBench.run(ds, e.create.formatted(table) + select(e, rows, columns) + (e.create.endsWith("(") ? ") t" : ""));
    }

    static void measure(String engine, String name, String sql, int rows, int warmup, int rounds, Connection jdbc, AdbcNativeConnection c, AdbcDataSource ds) {
        double[][] t = new double[3][rounds];
        try {
            for (int r = -warmup; r < rounds; r++) {
                for (int k = 0; k < 3; k++) {
                    int m = (k + Math.max(r, 0)) % 3;
                    if (m == 0 && jdbc == null) continue;
                    long start = System.nanoTime();
                    long n = m == 0 ? Bench.jdbc(jdbc, sql) : m == 1 ? Bench.adbc(c, sql, false) : Bench.dbeaver(ds, sql);
                    if (n != rows) throw new IllegalStateException(n + " rows");
                    if (r >= 0) t[m][r] = (System.nanoTime() - start) / 1e6;
                }
            }
        } catch (Exception ex) {
            System.out.println(engine + " " + name + " ERROR " + String.valueOf(ex.getMessage()).lines().findFirst().orElse(""));
            return;
        }
        for (double[] x : t) Arrays.sort(x);
        double j = t[0][rounds / 2], p = t[2][rounds / 2];
        double conversion = (p - t[1][rounds / 2]) * 1e6 / rows;
        if (jdbc == null) {
            System.out.printf(Locale.ROOT, "%-10s %-20s %8s %8.0f %8.0f %5.0f ns/row %8s   min - %.0f %.0f%n", engine, name, "-", t[1][rounds / 2], p, conversion, "-", t[1][0], t[2][0]);
            return;
        }
        System.out.printf(Locale.ROOT, "%-10s %-20s %8.0f %8.0f %8.0f %5.0f ns/row %7.1fx   min %.0f %.0f %.0f%n", engine, name, j, t[1][rounds / 2], p,
            conversion, j / p, t[0][0], t[1][0], t[2][0]);
    }
}
