-- Tables for TableData with ClickHouse. Usage: clickhouse-client --multiquery < clickhouse.sql. Creates the database adbc_types.
CREATE DATABASE adbc_types;
CREATE TABLE adbc_types.types_all (id UInt32, i8 Int8, u8 UInt8, i16 Int16, u16 UInt16, i32 Int32, u32 UInt32, i64 Int64, u64 UInt64, i128 Int128, u128 UInt128,
 i256 Int256, u256 UInt256, f32 Float32, f64 Float64, d9 Decimal(9,2), d18 Decimal(18,6), d38 Decimal(38,10), d76 Decimal(76,30), bo Bool, s String, ns Nullable(String),
 lc LowCardinality(String), ln LowCardinality(Nullable(String)), fs FixedString(16), da Date, d32 Date32, dt DateTime, dz DateTime('America/New_York'), d3 DateTime64(3),
 d6 DateTime64(6, 'Asia/Tokyo'), nd Nullable(DateTime), u UUID, e8 Enum8('chico' = -1, 'it\'s' = 2), e16 Enum16('a' = 1000), i4 IPv4, i6 IPv6, j JSON,
 ar Array(Int32), ad Array(DateTime), ae Array(Nullable(Enum8('x' = 1))), m Map(String, Int32), tp Tuple(a Int32, b String)) ENGINE = MergeTree ORDER BY id;
INSERT INTO adbc_types.types_all VALUES
 (1, -128, 255, -32768, 65535, -2147483648, 4294967295, -9223372036854775808, 18446744073709551615, -170141183460469231731687303715884105728, 340282366920938463463374607431768211455,
 -5, 115792089237316195423570985008687907853269984665640564039457584007913129639935, 1.5, 2.718281828459045, -1234567.89, 123456789012.000001, 1234567890123456789012345678.0123456789, 1.5, true,
 'it\'s \\ ñandú 🦆', 'x', 'lc', 'ln', 'abcdefghijklmnop', '2024-02-29', '1900-01-01', '2024-02-29 13:45:30', '2024-02-29 13:45:30', '2024-02-29 13:45:30.123', '2024-02-29 13:45:30.123456',
 '2024-02-29 13:45:30', '61f0c404-5cb3-11e7-907b-a6006ad3dba0', 'it\'s', 'a', '1.2.3.4', '2001:db8::1', '{"a": [1, 2]}', [1, 2], ['2024-02-29 13:45:30'], ['x', NULL], {'k': 1}, (1, 'b')),
 (2, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, false, '', NULL, '', NULL, '', '1970-01-01', '2299-12-31', 0, 0, 0, 0, NULL, toUUID('00000000-0000-0000-0000-000000000000'), 'chico', 'a',
 '0.0.0.0', '::', '{}', [], [], [], {}, (0, ''));
CREATE TABLE adbc_types.wide_100k ENGINE = MergeTree ORDER BY id AS SELECT number AS id, number * 3 AS big, number / 7 AS dbl, toDecimal64(number / 100, 2) AS price, concat('name ', toString(number)) AS name,
 repeat(char(97 + number % 26), 50) AS txt, toDate('2020-01-01') + number % 1000 AS d, toDateTime('2020-01-01 00:00:00') + number * 1003 AS ts, if(number % 10 = 0, NULL, number) AS nul FROM numbers(100000);
CREATE TABLE adbc_types.`Odd ``na"me` (`a b` Int32, `select` String, `quo"te` String) ENGINE = MergeTree ORDER BY `a b`;
INSERT INTO adbc_types.`Odd ``na"me` VALUES (1, 'x', '1'), (2, 'y\'z', 'back\\slash');
CREATE TABLE adbc_types.empty_t (a Int32, b String) ENGINE = Memory;
CREATE VIEW adbc_types.v_wide AS SELECT id, name FROM adbc_types.wide_100k WHERE id < 1000;
