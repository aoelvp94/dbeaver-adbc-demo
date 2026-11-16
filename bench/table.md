
### duckdb

| shape | (a) JDBC row-by-row | (b) ADBC Arrow batches | (c) ADBC + Object[] rows | (c') ADBC via plugin DBCResultSet | (c')/(a) speedup |
|---|---|---|---|---|---|
| narrow_1m | 51 ms · RSS 504 MB | 16 ms · RSS 306 MB | 82 ms · RSS 578 MB | 96 ms · RSS 601 MB | 0.53x |
| wide_1m | 997 ms · RSS 1539 MB | 85 ms · RSS 348 MB | 294 ms · RSS 1492 MB | 300 ms · RSS 1496 MB | 3.33x |
| wide_100k | 149 ms · RSS 724 MB | 16 ms · RSS 271 MB | 41 ms · RSS 352 MB | 40 ms · RSS 369 MB | 3.67x |

### sqlite

| shape | (a) JDBC row-by-row | (b) ADBC Arrow batches | (c) ADBC + Object[] rows | (c') ADBC via plugin DBCResultSet | (c')/(a) speedup |
|---|---|---|---|---|---|
| narrow_1m | 524 ms · RSS 293 MB | 222 ms · RSS 222 MB | 284 ms · RSS 549 MB | 287 ms · RSS 569 MB | 1.82x |
| wide_1m | 2178 ms · RSS 1326 MB | 729 ms · RSS 233 MB | 906 ms · RSS 1362 MB | 943 ms · RSS 1365 MB | 2.31x |
| wide_100k | 247 ms · RSS 441 MB | 78 ms · RSS 177 MB | 100 ms · RSS 299 MB | 102 ms · RSS 322 MB | 2.43x |
