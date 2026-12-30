DROP SCHEMA IF EXISTS adbc_types CASCADE;
CREATE SCHEMA adbc_types;
CREATE TABLE adbc_types.types_all AS SELECT 1 AS id, (-32768)::smallint AS si, (-9223372036854775808)::bigint AS bi, 1.5::real AS r, 2.718281828459045::float8 AS d,
 (-12345678.90)::numeric(10,2) AS de, 1234567890123456789012345678.0123456789::numeric(38,10) AS dl, true AS bo, 'it''s \ ñandú 🦆'::text AS v, 'ab'::char(5) AS c,
 '\x0001ff'::bytea AS bn, DATE '2024-02-29' AS da, TIME '13:45:30.123456' AS t, TIME '00:00:00' AS t0, TIMESTAMP '1969-12-31 23:59:59.999999' AS ts, TIMESTAMP '2024-02-29' AS ts0,
 TIMESTAMPTZ '2024-02-29 13:45:30.123456+00' AS tz, INTERVAL '1 month 2 days 3 hours' AS iv, '{"a": 1}'::json AS j, '61f0c404-5cb3-11e7-907b-a6006ad3dba0'::uuid AS u,
 '1.2.3.4'::inet AS ip, '12.34'::money AS mo, int4range(1, 5) AS ra, ARRAY[1, 2] AS ar;
CREATE TABLE adbc_types.wide_100k AS SELECT i AS id, i / 7.0::float8 AS dbl, 'name ' || i AS name, DATE '2020-01-01' + i % 1000 AS d, nullif(i % 10, 0) AS nul FROM generate_series(1, 100000) i;
CREATE TABLE adbc_types."odd ""name" AS SELECT * FROM (VALUES (1, 'x', '1'), (2, 'y''z', 'back\slash')) AS t ("a b", "select", "quo""te");
CREATE TABLE adbc_types.empty_t (a int, b text);
CREATE VIEW adbc_types.v_wide AS SELECT id, name FROM adbc_types.wide_100k WHERE id <= 1000;
