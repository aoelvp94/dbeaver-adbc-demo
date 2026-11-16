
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
