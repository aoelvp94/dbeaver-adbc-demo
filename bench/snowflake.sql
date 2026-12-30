-- Timestamps have at most 6 digits: the plugin reads microseconds, so a filter on a value with more finds no rows
CREATE SCHEMA IF NOT EXISTS "adbc_types";
CREATE OR REPLACE TABLE "adbc_types"."types_all" AS SELECT 1 AS "id", -9223372036854775808::NUMBER(38,0) AS "bi", 12345678901234567890123456789012345678::NUMBER(38,0) AS "nu", -12345678.90::NUMBER(18,2) AS "de",
 2.718281828459045::FLOAT AS "d", true AS "bo", 'it\'s \\ ñandú 🦆' AS "v", TO_BINARY('0001FF', 'HEX') AS "bn", '2024-02-29'::DATE AS "da", '13:45:30.123456789'::TIME(9) AS "ti",
 '1969-12-31 23:59:59.999999'::TIMESTAMP_NTZ(6) AS "tn", '2024-02-29 13:45:30.123456 +09:00'::TIMESTAMP_TZ(9) AS "tz", '2024-02-29 13:45:30.123456'::TIMESTAMP_LTZ(6) AS "tl",
 '00:00:00'::TIME AS "ti0", '2024-02-29'::TIMESTAMP_NTZ(6) AS "tn0", '2024-02-29 00:00:00 +09:00'::TIMESTAMP_TZ(6) AS "tz0",
 PARSE_JSON('{"a": 1}') AS "s_variant", ARRAY_CONSTRUCT(1, 2) AS "s_array", OBJECT_CONSTRUCT('a', 1) AS "s_object", TO_GEOGRAPHY('POINT(-58.38 -34.6)') AS "s_geography";
CREATE OR REPLACE TABLE "adbc_types"."dates" AS SELECT 1 AS "id", '0001-01-01'::DATE AS "d", '0001-01-01 00:00:00'::TIMESTAMP_NTZ(9) AS "ts" UNION ALL SELECT 2, '9999-12-31', '9999-12-31 23:59:59.999999' UNION ALL SELECT 3, NULL, NULL;
CREATE OR REPLACE TABLE "adbc_types"."wide_100k" AS SELECT "id", ("id" / 7)::FLOAT AS "dbl", 'name ' || "id" AS "name", DATEADD(day, MOD("id", 1000), '2020-01-01'::DATE) AS "d", IFF(MOD("id", 10) = 0, NULL, "id") AS "nul"
 FROM (SELECT ROW_NUMBER() OVER (ORDER BY 1) - 1 AS "id" FROM TABLE(GENERATOR(ROWCOUNT => 100000)));
CREATE OR REPLACE TABLE "adbc_types"."odd_name" ("select" STRING, "quo""te" STRING, "back`tick" INT);
INSERT INTO "adbc_types"."odd_name" VALUES ('x', '1', 1), ('y\'z', 'back\\slash', 2);
CREATE OR REPLACE TABLE "adbc_types"."empty_t" ("a" INT, "b" STRING);
CREATE OR REPLACE VIEW "adbc_types"."v_wide" AS SELECT "id", "name" FROM "adbc_types"."wide_100k" WHERE "id" < 1000;
