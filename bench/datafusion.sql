CREATE TABLE types_all AS SELECT * FROM (VALUES
 (1, arrow_cast(-128, 'Int8'), arrow_cast(255, 'UInt8'), arrow_cast(18446744073709551615, 'UInt64'), CAST(-1.5 AS REAL), 2.718281828459045, CAST('-12345678.90' AS DECIMAL(10,2)),
  CAST('1234567890123456789012345678.0123456789' AS DECIMAL(38,10)), true, 'it''s \ ñandú 🦆', DATE '2024-02-29', TIMESTAMP '2024-02-29 13:45:30.123456', arrow_cast('2024-02-29T13:45:30Z', 'Timestamp(Microsecond, Some("+00:00"))'), TIME '13:45:30.123',
  X'0001FF', [1, 2], struct(1, 'b'), arrow_cast('view', 'Utf8View'), arrow_cast('dict', 'Dictionary(Int32, Utf8)'))
 ) AS t (id, i8, u8, u64, f, d, de, dl, bo, v, da, ts, tz, t, bn, ar, st, vv, di);
CREATE TABLE wide_100k AS SELECT value AS id, value / 7.0 AS dbl, concat('name ', value) AS name, nullif(value % 10, 0) AS nul FROM generate_series(1, 100000);
CREATE TABLE "Odd ""name" AS SELECT * FROM (VALUES (1, 'x', '1'), (2, 'y''z', 'back\slash')) AS t ("a b", "select", "quo""te");
CREATE TABLE empty_t (a INT, b VARCHAR);
CREATE VIEW v_wide AS SELECT id, name FROM wide_100k WHERE id <= 1000;
