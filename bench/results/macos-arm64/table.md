
### duckdb

| shape | (a) JDBC row-by-row | (b) ADBC Arrow batches | (c) ADBC + Object[] rows | (c') ADBC via plugin DBCResultSet | (c')/(a) speedup |
|---|---|---|---|---|---|
| narrow_1m | 65 ms · RSS 640 MB | 27 ms · RSS 193 MB | 110 ms · RSS 603 MB | 101 ms · RSS 610 MB | 0.64x |
| wide_1m | 2306 ms · RSS 846 MB | 80 ms · RSS 262 MB | 754 ms · RSS 720 MB | 685 ms · RSS 658 MB | 3.37x |
| wide_100k | 172 ms · RSS 574 MB | 9 ms · RSS 187 MB | 36 ms · RSS 597 MB | 32 ms · RSS 658 MB | 5.38x |

### sqlite

| shape | (a) JDBC row-by-row | (b) ADBC Arrow batches | (c) ADBC + Object[] rows | (c') ADBC via plugin DBCResultSet | (c')/(a) speedup |
|---|---|---|---|---|---|
| narrow_1m | 411 ms · RSS 285 MB | 190 ms · RSS 160 MB | 248 ms · RSS 442 MB | 250 ms · RSS 444 MB | 1.64x |
| wide_1m | 3515 ms · RSS 480 MB | 689 ms · RSS 160 MB | 1163 ms · RSS 634 MB | 1152 ms · RSS 714 MB | 3.05x |
| wide_100k | 294 ms · RSS 416 MB | 70 ms · RSS 168 MB | 89 ms · RSS 600 MB | 131 ms · RSS 326 MB | 2.24x |
