CREATE DATABASE IF NOT EXISTS adbc_types;
DROP TABLE IF EXISTS adbc_types.types_all;
CREATE TABLE adbc_types.types_all USING parquet AS SELECT 1 AS id, CAST(-128 AS TINYINT) AS ti, CAST(-32768 AS SMALLINT) AS si, -9223372036854775808L AS bi, CAST(1.5 AS FLOAT) AS f, 2.718281828459045D AS d,
 -12345678.90BD AS de, CAST('1234567890123456789012345678.0123456789' AS DECIMAL(38,10)) AS dl, true AS bo, 'it\'s \\ ñandú 🦆' AS v, X'0001FF' AS bn, DATE '2024-02-29' AS da,
 TIMESTAMP '2024-02-29 13:45:30.123456' AS ts, TIMESTAMP_NTZ '1969-12-31 23:59:59.999999' AS tn, INTERVAL '1 02:03:04.5' DAY TO SECOND AS iv, INTERVAL '2-3' YEAR TO MONTH AS im,
 array(1, 2) AS ar, map('k', 1) AS m, named_struct('a', 1, 'b', 'x') AS st;
DROP TABLE IF EXISTS adbc_types.wide_100k;
CREATE TABLE adbc_types.wide_100k USING parquet AS SELECT id, id / 7D AS dbl, concat('name ', id) AS name, date_add(DATE '2020-01-01', CAST(id % 1000 AS INT)) AS d, IF(id % 10 = 0, NULL, id) AS nul FROM range(100000);
DROP TABLE IF EXISTS adbc_types.odd_name;
CREATE TABLE adbc_types.odd_name (`select` STRING, `quo"te` STRING, `back``tick` INT) USING parquet;
INSERT INTO adbc_types.odd_name VALUES ('x', '1', 1), ('y\'z', 'back\\slash', 2);
DROP TABLE IF EXISTS adbc_types.empty_t;
CREATE TABLE adbc_types.empty_t (a INT, b STRING) USING parquet;
CREATE OR REPLACE VIEW adbc_types.v_wide AS SELECT id, name FROM adbc_types.wide_100k WHERE id < 1000;
