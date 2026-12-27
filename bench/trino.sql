-- Tables for TableData with Trino, in its memory catalog. Usage: trino < trino.sql
CREATE TABLE memory.default.types_all AS SELECT * FROM (VALUES
 (1, TINYINT '-128', SMALLINT '-32768', INTEGER '-2147483648', BIGINT '-9223372036854775808', REAL '1.5', DOUBLE '2.718281828459045', DECIMAL '-12345678.90', DECIMAL '1234567890123456789012345678.0123456789', true,
 'it''s \ ñandú 🦆', CAST('ab' AS CHAR(5)), X'0001FF', DATE '2024-02-29', TIMESTAMP '2024-02-29 13:45:30', TIMESTAMP '2024-02-29 13:45:30.123456', TIMESTAMP '2024-02-29 13:45:30.123 UTC', TIME '13:45:30.123',
 UUID '61f0c404-5cb3-11e7-907b-a6006ad3dba0', JSON '{"a": [1, 2]}', ARRAY[1, 2])) AS t (id, ti, si, i, bi, r, d, de, dl, bo, v, c_trino, vb, da, ts0, ts6, tz, t, u, j, ar);
CREATE TABLE memory.default.wide_100k AS SELECT a.n * 1000 + b.n AS id, (a.n * 1000 + b.n) / 7e0 AS dbl, concat('name ', CAST(a.n * 1000 + b.n AS VARCHAR)) AS name, date_add('day', b.n, DATE '2020-01-01') AS d
 FROM UNNEST(sequence(0, 99)) a(n) CROSS JOIN UNNEST(sequence(0, 999)) b(n);
CREATE TABLE memory.default."odd ""name" ("a b" INTEGER, "select" VARCHAR, "quo""te" VARCHAR);
INSERT INTO memory.default."odd ""name" VALUES (1, 'x', '1'), (2, 'y''z', 'back\slash');
CREATE TABLE memory.default.empty_t (a INTEGER, b VARCHAR);
CREATE VIEW memory.default.v_wide AS SELECT id, name FROM memory.default.wide_100k WHERE id < 1000;
