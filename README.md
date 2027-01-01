# dbeaver-adbc-demo

Prototype [DBeaver](https://github.com/dbeaver/dbeaver) Community Edition data source plugin for [ADBC](https://arrow.apache.org/adbc/) (Arrow Database Connectivity). It is a personal demo, not an official DBeaver plugin, and nothing here has been opened upstream.

The plugin follows the non-JDBC (WMI-style) model: SQL results arrive as Arrow record batches through `adbc-driver-jni` 0.25.0, and `AdbcResultSet` implements DBeaver's `DBCResultSet`. The navigator walks catalogs, schemas and tables with ADBC `GetObjects` / `GetTableSchema`. Tables and views have a Data tab with paging, filters, sorting and row counts. In DuckDB, SQLite, PostgreSQL, MySQL, MariaDB and SQL Server it can also [change rows and import data](#edit-and-import-data). Drivers in the list: `adbc_duckdb`, `adbc_sqlite`, `adbc_mysql`, `adbc_mariadb`, `adbc_mssql`, `adbc_databricks`, `adbc_redshift`, `adbc_clickhouse`, `adbc_trino`, `adbc_spark`, `adbc_datafusion`, `adbc_bigquery`, `adbc_snowflake`, `adbc_flightsql`, `adbc_custom`. The native driver libraries are not included.

Upstream base: [dbeaver/dbeaver](https://github.com/dbeaver/dbeaver) `devel` at [`d1c64bacdd0b57e30020b60376f62da78e2e521b`](https://github.com/dbeaver/dbeaver/commit/d1c64bacdd0b57e30020b60376f62da78e2e521b) (2026-11-16).

## Layout

- `plugin/org.jkiss.dbeaver.ext.adbc/`: plugin sources (no jars). `arrow/` is the JNI connection, Arrow-to-Java value mapping and `GetObjects` parser; `model/` is the DBeaver data source, session, statement, result set and navigator objects.
- `plugin/org.jkiss.dbeaver.ext.adbc.ui/`: the connection page, in its own bundle like DBeaver's other `.ui` plugins.
- `dbeaver-adbc-plugin.patch`: `git` diff against `d1c64ba` (plugin sources plus two `<module>` lines in `plugins/pom.xml`). The patch does not include `lib/*.jar` or `icons/`.
- `bench/`: harness sources, `run_bench.sh`, `report.py`, results (`BENCH.md`, `bench.json`, `parity-*.json`).
- `screenshots/`: SQL editor grid, navigator, and table editor taken from a local CE build under Xvfb, plus `table-editor-macos.png` from a native macOS build.
- `scripts/fetch-plugin-libs.sh`: downloads the Arrow / ADBC Java jars into `lib/` (Maven Central).
- `scripts/check-engine.py`: starts a database, tests the plugin with it and removes it ([AGENTS.md](AGENTS.md)).
- `scripts/build-plugin.sh`, `scripts/check-release.py`: build the two plugin jars, and check them in a released DBeaver.

## Apply the patch and build

Needs JDK 21 and Maven. DBeaver also expects [dbeaver-common](https://github.com/dbeaver/dbeaver-common) and [datadam-api](https://github.com/dbeaver/datadam-api) as sibling clones.

```bash
git clone https://github.com/dbeaver/dbeaver.git
git clone https://github.com/dbeaver/dbeaver-common.git
git clone https://github.com/dbeaver/datadam-api.git
git -C dbeaver checkout d1c64bacdd0b57e30020b60376f62da78e2e521b

# from this demo repo
git -C dbeaver apply --check /path/to/dbeaver-adbc-demo/dbeaver-adbc-plugin.patch
git -C dbeaver apply /path/to/dbeaver-adbc-demo/dbeaver-adbc-plugin.patch
cp -a /path/to/dbeaver-adbc-demo/plugin/org.jkiss.dbeaver.ext.adbc/icons \
      dbeaver/plugins/org.jkiss.dbeaver.ext.adbc/
/path/to/dbeaver-adbc-demo/scripts/fetch-plugin-libs.sh \
      dbeaver/plugins/org.jkiss.dbeaver.ext.adbc/lib

export JAVA_HOME="${JAVA_HOME:-$(dirname $(dirname $(readlink -f $(which java))))}"
# both plugins and the DBeaver modules they need (seconds once the p2 cache is warm)
P=:org.jkiss.dbeaver
mvn -f dbeaver/product/aggregate/pom.xml -B -T3 -DskipTests \
    -pl :org.jkiss.utils,$P.model,$P.model.nio,$P.model.rcp,$P.registry,$P.ui,$P.ui.navigator,$P.ui.editors.base,$P.ui.editors.connection,$P.ext.adbc,$P.ext.adbc.ui \
    package
# full CE product (a few minutes)
mvn -f dbeaver/product/aggregate/pom.xml -B -T2 -DskipTests -Pproduct-dbeaver-ce package
```

After the product build, install both plugin jars. The script copies a jar into the CE distribution and registers it in `configuration/org.eclipse.equinox.simpleconfigurator/bundles.info`:

```bash
for p in org.jkiss.dbeaver.ext.adbc org.jkiss.dbeaver.ext.adbc.ui; do
  scripts/install-plugin.sh /path/to/dbeaver/plugins/$p/target/$p-1.0.0-SNAPSHOT.jar /path/to/dbeaver-ce
done
```

`install-plugin.sh` also works on a released DBeaver, without the CE product build. GitHub Actions checks 26.0.0 and 26.3.1 with DuckDB and SQLite on Linux (x86_64 and arm64), macOS (arm64) and Windows (x86_64), see [Automatic checks](#automatic-checks). The connection form and the Data tab were tried by hand on macOS only. Other releases are not tested. On Windows, run the script in Git Bash. "Import Data" may show in 26.0.0, but it cannot write to ADBC connections.

## Automatic checks

[`checks.yml`](.github/workflows/checks.yml) runs for every pull request and on `main`. It builds the two jars with `scripts/build-plugin.sh`, and `scripts/check-release.py` installs them in a released DBeaver. There it runs the harness in `bench/` with DBeaver's own code and Java (overlapping queries, isolated connections, the Data tab, and values compared with JDBC), then starts DBeaver and waits until it connects to DuckDB and SQLite.

The databases that need a server are not part of these checks. `scripts/check-engine.py` tests each of them with one command: see [AGENTS.md](AGENTS.md), for reviewers and their AI agents. To run the checks above on your computer (JDK 21 for the first line, JDK 25 for the last):

```bash
scripts/build-plugin.sh /tmp/dbeaver-build dist
bench/fetch-native.sh
python3 scripts/check-release.py 26.3.1 dist/org.jkiss.dbeaver.ext.adbc.jar dist/org.jkiss.dbeaver.ext.adbc.ui.jar
```

## Connect

In DBeaver, choose Database > New Database Connection > ADBC and pick a driver:

- DuckDB and SQLite: the database file (or `:memory:`) and the driver library, for example `libduckdb.dylib`. Without a library, the ADBC driver manager looks for an installed driver named `duckdb` or `sqlite`.
- MySQL and MariaDB: the database URI, the user and password, and the driver library (see [MySQL](#mysql)).
- SQL Server: the database URI, the user and password, and the driver library (see [SQL Server](#sql-server)).
- Databricks: the address of a SQL warehouse and the driver library; sign in with the browser or a token (see [Databricks](#databricks)).
- Redshift: the endpoint, the user and password, and the driver library (see [Redshift](#redshift)).
- ClickHouse, Trino, Spark and DataFusion: see [below](#clickhouse-trino-spark-and-datafusion).
- BigQuery: the project ID, with the Google login of your computer (see [BigQuery](#bigquery)).
- Snowflake: the account, and a user with a key pair or password (see [Snowflake](#snowflake)).
- Flight SQL: the server address, user and password (see [Flight SQL](#flight-sql)).
- Custom: the database URI, the driver library or the name of an installed driver, and the user and password. The driver's entrypoint and the name of the option that takes the URI are optional.

Other ADBC options go in the "Driver properties" tab. A connection string on the command line works too:

```text
./dbeaver -con "driver=adbc_duckdb|name=DuckDB via ADBC|database=/path/to/bench.duckdb|prop.adbc.driver=/path/to/libduckdb.so|connect=true|openConsole=true"
```

`adbc.driver`, `adbc.entrypoint` and `adbc.database-option` can be overridden per connection.

### PostgreSQL

Use the custom driver (`adbc_custom`) with the library from the [`adbc-driver-postgresql`](https://pypi.org/project/adbc-driver-postgresql/) wheel (`adbc_driver_postgresql/libadbc_driver_postgresql.so`; tested with 1.13.0 on macOS arm64 and PostgreSQL 15):

```text
./dbeaver -con "driver=adbc_custom|name=PostgreSQL via ADBC|database=postgresql://user@host:5432/db|prop.adbc.driver=/path/to/libadbc_driver_postgresql.so|connect=true|openConsole=true"
```

The driver takes the user and password only in the URI, so for `postgresql://` addresses the plugin adds the ones from the form to it.

The driver streams results with `COPY` by default, and PostgreSQL allows one `COPY` at a time per connection. The plugin shares one connection, so a second query broke the first result or put its own rows in it without an error. The plugin therefore decides for each query:

- **All rows** (exports, for example) come through `COPY`. The first rows arrive at once and the result does not have to fit in memory. If other work starts on the connection, the plugin first reads the rest of the open result into memory. If a result is closed early, it cancels the query. An error in a later row shows up after the rows before it.
- **A page of rows** (200 by default) is a plain query, `SELECT * FROM (...) q LIMIT n`.
- **Everything else** goes without `COPY`, and the driver reads the whole result into memory first: `SHOW`, `EXPLAIN`, queries in an open transaction (cancelling one would make the transaction fail), queries that contain words like `INSERT`, `UPDATE` or `INTO` (even in a string or a name), and other databases that use the PostgreSQL driver.

`local.bench.Postgres <driver library> <uri>` checks this. On macOS arm64, reading 1M rows takes 0.5x to 0.75x the time of JDBC with the published driver (1.13.0), which was compiled without optimization, and less with an optimized one ([numbers](bench/BENCH.md#all-rows-through-copy)).

### MySQL

Choose MySQL and use a URI such as `mysql://host:3306/database`. The driver is the [ADBC Driver Foundry's](https://docs.adbc-drivers.org/drivers/mysql/) (Apache 2.0). Either install it with "Install driver..." in the connection settings, which runs `dbc install mysql`, and leave the library field empty, or choose the library file. Tested with driver 0.9.0 on macOS arm64 and MySQL 8.4, both ways (`dbc` 0.3.1).

```text
./dbeaver -con "driver=adbc_mysql|name=MySQL via ADBC|database=mysql://host:3306/db|user=me|prop.adbc.driver=/path/to/libadbc_driver_mysql.dylib|connect=true|openConsole=true"
```

What the plugin does differently for this driver:

- The driver streams one result at a time per connection. When anything else ran on the connection, even a metadata lookup, the open result ended early without an error. The plugin now reads the rest of that result into memory first.
- Row limits use `sql_select_limit`, as the driver receives all rows of a result before it closes it. When a larger result is closed early, the plugin cancels the query.
- Decimals of up to 18 digits arrive as 8-byte values, or 4-byte ones up to 9 digits. Arrow Java reads 16 bytes for each and returned wrong numbers, so the plugin reads them itself.
- Dates such as `0000-00-00` show as NULL, like in DBeaver's MySQL connections over JDBC. `BIT` columns show as numbers.
- Names go in backticks, and backslashes in filter values are escaped.

`local.bench.MySql <driver library> <uri>` checks this; `bench/mysql.sql` creates tables for `local.bench.TableData mysql <driver library> <uri>`. Decimals of up to 9 digits need the class `ShortDecimals` for results of more than 512 rows, because of [a gap in Arrow Java](https://github.com/apache/arrow-java/issues/1228). [Speed compared with JDBC](bench/BENCH.md#mysql-mariadb-clickhouse-trino-spark-and-flight-sql).

MariaDB has its [own driver](https://docs.adbc-drivers.org/drivers/mariadb/), which behaves the same way and gets the same treatment. Choose MariaDB and use a URI such as `mariadb://host:3306/database`. Tested with driver 0.2.0 on macOS arm64 and MariaDB 11.4, with the same checks. A `TIME` below 0 or from 24 hours on works there. The driver returns a `DECIMAL` of more than 38 digits as text, and the plugin makes a number of it. It also leaves out the reference system (SRID) of a spatial value, so a value copied to another table with "Import Data" has none (0).

### SQL Server

Choose SQL Server and use a URI such as `mssql://host:1433?database=database`, with the user and password in the form. The driver is [Columnar's](https://docs.adbc-drivers.org/drivers/mssql/). It is free to use but not open source. Tested with driver 1.9.0 on macOS arm64 and SQL Server 2022 (Developer Edition) in Docker, signing in with a password. Azure SQL, Fabric and signing in with Microsoft Entra ID were not tested.

- When other work started on the connection while a result was open, the driver waited forever. The plugin reads the rest of that result into memory first.
- `GetTableSchema` fails for a table with a `ROWVERSION` column, and the next query then waits forever. The plugin reads the columns with `SELECT TOP 0` instead.
- Row limits use `SET ROWCOUNT`, only for statements that change no rows. The Data tab uses `OFFSET ... FETCH`.
- The driver marks `DATETIME`, `DATETIME2` and `SMALLDATETIME` as UTC, although they have no time zone. The plugin shows them without one, and a `DATETIMEOFFSET` with its own offset. `SQL_VARIANT` values show as text.
- By default, the driver encrypts only the login. The plugin adds `encrypt=true` to the URI, unless it already has the setting, and does not check the server's certificate, which is what the driver does too. To check it, add `encrypt=true&TrustServerCertificate=false`.
- The driver takes three times as long as JDBC to read decimals. When a query reads all rows, as an export does, the plugin runs it inside `EXEC ... WITH RESULT SETS`, so that the server sends the bytes of `DECIMAL` and `MONEY` values, and makes the numbers itself. The plugin also asks for network packets of 16 KB instead of 4, unless the URI has a `packet size`. With both, the plugin is [about as fast as JDBC](bench/BENCH.md#mysql-mariadb-clickhouse-trino-spark-and-flight-sql); without, it was 0.7x.
- Names go in brackets, and text with characters outside ASCII gets the `N` prefix. `GO` separates statements.

Limits of the driver:

- It cuts the last of the seven decimals of a second in `DATETIME2` and `DATETIMEOFFSET`. A filter by such a value finds nothing, and a row cannot be changed if its key has one.
- A query with a `HIERARCHYID` column fails, and so does the Data tab of its table. `column.ToString()` in the query shows it.

`local.bench.Servers mssql`, `local.bench.TableData mssql` and `local.bench.Edit mssql`, each with `<driver library> <uri>`, check this, with the tables of `bench/mssql.sql`.

### Databricks

Choose Databricks and use the "Server hostname" and "HTTP path" from the warehouse's connection details:

```text
databricks://<server hostname>:443<HTTP path>
```

Leave the password empty to sign in with the browser, or enter an access token there. The user name is not used. The driver is the [ADBC Driver Foundry's](https://docs.adbc-drivers.org/drivers/databricks/) (Apache 2.0). Tested with driver 0.5.0 on macOS arm64 and a serverless warehouse of the Databricks Free Edition, signing in with the browser. The token was only tested with a local stand-in server.

What the plugin does differently for this driver:

- Browser sign-in uses the driver's separate options instead of the URI. With a URI, a library that the driver uses completes only the first sign-in of each process, so every later connection in the same DBeaver would hang. This still happens if the URI has `authType=OauthU2M` or parameters other than `catalog` and `schema`.
- The driver runs a query per schema to list tables, so the plugin reads the tables of a schema when you open it.
- The driver does not report table columns, so the plugin takes them from an empty query on the table.
- Names go in backticks, and quotes in filter values are escaped with a backslash, as some Databricks versions read `'it''s'` as `its`.

`local.bench.Databricks <driver library> <uri>` checks this. It only reads, and may open the browser twice to sign in. [Speed compared with JDBC](bench/BENCH.md#mysql-mariadb-clickhouse-trino-spark-and-flight-sql).

### Redshift

Choose Redshift and use `redshift://<endpoint>:5439/<database>`, with the user and password in the form. The driver is [Columnar's](https://docs.adbc-drivers.org/drivers/redshift/). It is free to use but not open source. Tested with driver 1.11.0 on macOS arm64 and Redshift Serverless (4 RPU), signing in with a password.

- The driver refuses other work on a connection while a result is open, so the plugin reads the rest of that result into memory first.
- It receives all rows of a result before it closes it, so the plugin adds `LIMIT` to a query that has none.
- Backslashes in filter values are escaped.
- When the encrypted connection fails, the driver tries again without encryption. The plugin adds `sslmode=require` to the URI, so it fails instead, unless the URI already has an `sslmode`.

`local.bench.Redshift <driver library> <uri>` checks this; `bench/redshift.sql` has tables for `local.bench.TableData server <driver library> <uri> adbc_types bench/redshift.sql`. A new Redshift Serverless may refuse connections for a few minutes after AWS shows it as available.

### ClickHouse, Trino, Spark and DataFusion

| Database | URI | Tested on macOS arm64 with |
|---|---|---|
| [ClickHouse](https://docs.adbc-drivers.org/drivers/clickhouse/) | `http://host:8123/?database=default` | driver 0.1.2, ClickHouse 26.12 |
| [Trino](https://docs.adbc-drivers.org/drivers/trino/) | `trino://user@host:8080/catalog?SSL=false` | driver 0.9.0, Trino 484 |
| [Spark](https://docs.adbc-drivers.org/drivers/spark/) | `spark://host:15002?api=connect&auth_type=none&tls=false` | driver 0.5.0, Spark Connect 4.3 |
| [DataFusion](https://docs.adbc-drivers.org/drivers/datafusion/) | none, it runs inside DBeaver | driver 0.30.0 |

Install the drivers with `dbc install <name>` or choose the library file. `SSL=false` and `tls=false` are for servers without encryption: leave them out for the others. Logins with a password were tested only with ClickHouse.

What the plugin does differently for ClickHouse:

- The driver uses one ClickHouse session per connection, and ClickHouse refuses a second query in a session while one runs. The plugin gives each query its own session. So `SET`, `USE` and temporary tables do not last until the next query: put `SETTINGS` in the query and the database in the URI.
- The driver does not list databases and tables, so the plugin reads them from `system.databases` and `system.tables`.
- `DateTime`, `Enum`, `IPv4`, `IPv6` and 128 and 256-bit integers arrive as plain numbers or bytes. The plugin asks the server for the column types with `DESCRIBE` and converts them, also in arrays, but not in maps and tuples. `JSON` arrives as text.
- The driver cannot cancel. The plugin cancels with `KILL QUERY`, which needs that permission.
- On `localhost`, `127.0.0.1` and `[::1]` the plugin turns off HTTP compression, which takes the server longer than sending the data. If the address leads to another computer, as with an SSH tunnel, add `enable_http_compression=1` to the URI. On a fast network, `enable_http_compression=0` can help with other servers ([numbers](bench/BENCH.md#mysql-mariadb-clickhouse-trino-spark-and-flight-sql)).
- Long numbers in filter values go in quotes, as ClickHouse would round them. This also applies to DataFusion.

For Trino, an open result is read into memory before other work, as for MySQL, and queries without a limit get one. Dates, times and UUIDs in filters get their type, as in `DATE '2024-02-29'`. For Spark, names, strings, limits and the list of tables work as described for Databricks and Redshift.

The plugin refuses Spark's Thrift protocol (`api=thrift+binary` or `thrift+http`, HiveServer2). In the tests with Spark 4.3, over `thrift+binary`, the driver returned only the first 65,536 rows of a result, without an error.

DataFusion starts empty. To read a file, run for example `SELECT * FROM '/path/to/file.parquet'` or `CREATE EXTERNAL TABLE t STORED AS PARQUET LOCATION '/path/to/file.parquet'`.

`local.bench.Servers clickhouse|trino|spark|datafusion <driver library> <uri>` checks this. `bench/clickhouse.sql`, `trino.sql`, `spark.sql` and `datafusion.sql` have tables for `local.bench.TableData server <driver library> <uri>`. [Speed compared with JDBC](bench/BENCH.md#mysql-mariadb-clickhouse-trino-spark-and-flight-sql) for ClickHouse, Trino and Spark. DataFusion has no official JDBC driver.

chDB is not in the list: its driver (26.12.0) crashed the whole Java process, which would close DBeaver.

### BigQuery

Choose BigQuery and use `bigquery:///<project ID>`. The driver is the [ADBC Driver Foundry's](https://docs.adbc-drivers.org/drivers/bigquery/) (Apache 2.0). Tested with driver 1.17.0 on macOS arm64.

It signs in with your computer's Google login, from `gcloud auth application-default login`. For a service account, add `?OAuthType=1&AuthCredentials=<path of the key file>` to the URI; this was not tested.

- The driver sends a default dataset with every query, and BigQuery refuses an empty one. Without `DatasetId` in the URI, the plugin sends `no_default_dataset`, so tables need their dataset in the query: `SELECT * FROM my_dataset.my_table`. With `?DatasetId=my_dataset` they do not.
- For a page of rows, the plugin adds `LIMIT` to a query that has none. On a query with 5M rows, that halved the time to the first 200. It does not lower the bytes that BigQuery bills.
- The plugin turns on the driver's `bigquery.query.job_creation_mode=optional`. Small results then take about 0.5 s instead of 2 to 3. The driver calls this experimental and says that some types may be wrong. With and without it, all the types tried gave the same values. To turn it off, set it to `required` in "Driver properties".
- A NULL array shows as an empty one. `GEOGRAPHY` shows as text and does not work in a filter by value.

`local.bench.Servers bigquery` checks this; `bench/bigquery.sql` has the tables for `local.bench.TableData`. [Speed compared with JDBC](bench/BENCH.md#bigquery).

### Snowflake

Choose Snowflake and use `snowflake://<organization>-<account>/<database>?warehouse=<warehouse>`. The driver is the [ADBC Driver Foundry's](https://docs.adbc-drivers.org/drivers/snowflake/) (Apache 2.0). Tested on macOS arm64 with a trial account, signing in with a key pair. The password login was only tested with a local stand-in server.

For a key pair, enter the user and leave the password empty, add `&authenticator=SNOWFLAKE_JWT` to the URI, and set `adbc.snowflake.sql.client_option.jwt_private_key` to the key file in "Driver properties".

- Next to a URI, the driver ignores its user and password options, so the plugin puts the ones from the form into the URI.
- By default the driver reads timestamps in nanoseconds, which silently turned the year 0001 into 1754. The plugin asks for microseconds. Digits after the sixth are lost, and a filter on such a value finds no rows. Set `adbc.snowflake.sql.client_option.max_timestamp_precision` in "Driver properties" to change this.
- For a page of rows, the plugin sets the session's `ROWS_PER_RESULTSET`, as Snowflake otherwise computes the whole result before the first row. A value you set yourself does not last.
- `VARIANT`, `ARRAY`, `OBJECT` and `GEOGRAPHY` show as JSON text and do not work in a filter by value. `MAP` and `GEOMETRY` also show as JSON text, and `VECTOR` as a list; filters on these three were not tried. `DECFLOAT` shows as its two parts, exponent and significand, instead of a number.

`local.bench.Servers snowflake` checks this; `bench/snowflake.sql` has the tables for `local.bench.TableData`. [Speed compared with JDBC](bench/BENCH.md#snowflake).

### Flight SQL

Choose Flight SQL and use `flightsql://host:port`. The connection is encrypted; add `?transport=tcp` for a server without encryption. The driver is Apache Arrow's.

Tested only with driver 1.13.2 on macOS arm64 and [GizmoSQL](https://github.com/gizmodata/gizmosql) 1.42.5 (DuckDB), without encryption. Other servers, such as Dremio or StarRocks, may need changes of their own. In GizmoSQL, other work in the session ended an open result with an error, so the plugin reads that result into memory first and adds `LIMIT` to a query that has none.

`local.bench.Servers gizmosql` checks this; `bench/gizmosql.sql` has the tables for `local.bench.TableData`. [Speed compared with JDBC](bench/BENCH.md#mysql-mariadb-clickhouse-trino-spark-and-flight-sql).

### macOS (Apple Silicon)

`adbc-driver-jni` 0.25.0 ships `libadbc_driver_jni.dylib` for `aarch_64`, so the plugin runs natively. `bench/fetch-native.sh` picks the DuckDB and SQLite drivers for the current OS and architecture (`libduckdb.dylib`; the SQLite wheel keeps the `.so` name on macOS). The CE build writes `DBeaver.app` under `dbeaver/product/community/target/products/org.jkiss.dbeaver.core.product/macosx/cocoa/aarch64/`; install both plugins into it with `scripts/install-plugin.sh <plugin-jar> <DBeaver.app>`.

```bash
bench/fetch-native.sh
JAVA_HOME=/path/to/jdk-21/Contents/Home \
  scripts/run-macos.sh /path/to/DBeaver.app duckdb /path/to/demo.duckdb
```

`scripts/run-macos.sh` starts DBeaver with its own workspace (`-data`, default `dbeaver-ce-local/workspace`), so it does not open or change the connections of an installed DBeaver in `~/Library/DBeaverData`. The built product has no bundled JRE, so `JAVA_HOME` must point to a JDK 21. Quit DBeaver before launching it again for the other engine: a second launch on the same workspace waits instead of opening the connection in the running window.

## Benchmark

Local box: 8 vCPU, 15 GB RAM, Linux x86_64, Temurin JDK 21.0.13. Generated 2026-11-16 14:18 (UTC+4). Every cell is the warm median of 5 measured rounds after 2 warmup rounds, each engine/shape/mode combination in a fresh JVM (`-Xms2g -Xmx2g`). RSS is process peak (`VmHWM`). Raw data: `bench/bench.json`.

Same database file for both paths. DuckDB: JDBC `org.duckdb:duckdb_jdbc:2.0.0.1` vs ADBC `libduckdb.so` v2.0.0 (`duckdb_adbc_init`). SQLite: JDBC `org.xerial:sqlite-jdbc:3.54.1.0` vs ADBC `adbc-driver-sqlite` 1.13.0. Java ADBC: `adbc-driver-jni` 0.25.0, Arrow 19.0.0.

Shapes are `SELECT * FROM <table>`: `narrow_1m` (1M rows × 4 numeric columns), `wide_1m` / `wide_100k` (11 mixed columns). Modes: (a) JDBC row-by-row typed getters; (b) ADBC Arrow batches only; (c) ADBC plus `Object[]` rows via `ArrowValues`; (c') the plugin path `AdbcDataSource` → `AdbcSession` → `AdbcStatement` → `AdbcResultSet` + `DBDValueHandler.fetchValueObject()`.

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

On wide, mixed-type results the plugin path beats JDBC by 3.3x–3.7x on DuckDB and 2.3x–2.4x on SQLite (997 → 300 ms and 2178 → 943 ms at 1M wide rows). Raw Arrow (b) is up to 12x faster than JDBC on DuckDB and keeps RSS around 350 MB instead of 1.5 GB. The exception is DuckDB `narrow_1m`: JDBC 51 ms vs plugin 96 ms, because DuckDB JDBC 2.x already fetches vectorized chunks and boxing four primitive columns costs more than JDBC getters. The plugin now converts numeric columns a batch at a time, which brings that case level with JDBC (see [Batch-wise column conversion](bench/BENCH.md#batch-wise-column-conversion)); the tables here were measured before that change.

Full write-up, type-parity tables and reproduce steps: [`bench/BENCH.md`](bench/BENCH.md). Native driver libraries and generated `data/bench.duckdb` / `data/bench.sqlite` are not committed (they are large); `bench/fetch-native.sh` downloads `libduckdb.so` and `libadbc_driver_sqlite.so` into `bench/native/`. The harness needs the plugin jar plus `org.jkiss.dbeaver.model` and `org.jkiss.utils` from the DBeaver build (see `bench/run_bench.sh` and `bench/pom.xml`).

### macOS arm64 (Apple M4)

Same benchmark on an Apple M4 (10 cores, 24 GB), warm median of 9 rounds, plugin path (c') vs JDBC (a):

| engine | narrow_1m | wide_1m | wide_100k |
|---|---|---|---|
| duckdb | 101 vs 65 ms (0.64x) | 685 vs 2306 ms (3.37x) | 32 vs 172 ms (5.38x) |
| sqlite | 250 vs 411 ms (1.64x) | 1152 vs 3515 ms (3.05x) | 131 vs 294 ms (2.24x) |

The machine had background load (1-minute load average 7.8–18.5 on 10 cores, from a Docker VM and other apps), so treat these as indicative. The pattern matches Linux: ADBC wins on wide, mixed-type results, and DuckDB `narrow_1m` was the one shape where JDBC was faster, until the batch-wise column conversion closed that gap.

These tables use Java 21. With the Java 25 that DBeaver 26.3.1 ships, and the current plugin, the advantage on SQLite is smaller (1M rows, median in ms, plugin vs JDBC):

| engine | narrow_1m | wide_1m |
|---|---|---|
| duckdb | 33 vs 37 (1.1x) | 194 vs 1370 (7.0x) |
| sqlite | 200 vs 221 (1.1x) | 1066 vs 1600 (1.5x) |
| postgresql | 171 vs 328 (1.9x) | 881 vs 1183 (1.3x) |

The published SQLite and PostgreSQL drivers for macOS arm64 are compiled without optimization. With drivers compiled with `-O2`, the plugin is 1.3x to 1.9x as fast as JDBC on SQLite and 2.3x to 2.4x on PostgreSQL ([details](bench/BENCH.md#java-25-as-in-dbeaver-2631)).

Full table, caveats and raw data: [`bench/BENCH.md`](bench/BENCH.md#macos-arm64-apple-m4) and `bench/results/macos-arm64/`. Type parity on macOS matches the Linux results.

## Type parity

Values were compared after normalizing Java classes (for example `java.sql.Timestamp` vs `LocalDateTime`, or `BigDecimal` scale). Full output: `bench/parity-duckdb.json`, `bench/parity-sqlite.json`.

On DuckDB, numeric, decimal, string, binary, boolean, date, timestamp and nested (list/struct/map) columns matched for the 100k-wide table (100,000 rows). Known representation differences, not value errors:

- `TIME`: JDBC `13:45:30` vs ADBC `13:45:30.123456` (JDBC drops fractional seconds).
- `INTERVAL`: JDBC `1 day 02:00:00` vs ADBC `P1D PT2H` (`arrow.PeriodDuration`).
- `UUID`: JDBC `java.util.UUID` vs ADBC `String`.
- `FLOAT`: JDBC `Double` vs ADBC `Float`.
- `TINYINT`: JDBC `Short` vs ADBC `Byte`.

On SQLite, integer columns are JDBC `Integer` vs ADBC `Long` (SQLite has no distinct integer widths); values compared equal.

`local.bench.TableData` reads every table the way the Data tab does (pages, counts, sorting, and a filter on each column by one of its values) and compares the column types of the table with those of the result.

A wider set of 55 single-type and edge-case tables is covered in [Type coverage](bench/BENCH.md#type-coverage).

## Edit and import data

In DuckDB, SQLite, PostgreSQL, MySQL, MariaDB and SQL Server, tables can be edited in the Data tab and filled with "Import Data". Views stay read-only.

- Edit in the table's own Data tab. The result of a query in the SQL editor is read-only when the query does not name the database and schema of the table. ADBC does not tell which table a column comes from, and a temporary table can have the same name as another one.
- The plugin reads the primary key of the table to find the row to change. Without one, DBeaver asks which columns identify it.
- Each saved row is a statement of its own, and so is each group of up to 1,000 imported rows. There are no transactions: if one fails, the earlier ones stay.
- An empty (NULL) value in a new row is left out, so that the column gets its default.
- Values that the database makes, such as an automatic number, show after a refresh.
- List, struct and map columns cannot be changed. DuckDB refuses new values for `BIT` and `BIGNUM`, and SQL Server for `ROWVERSION` and `IDENTITY` columns: leave them out of an import.
- A value written into a SQL Server `SQL_VARIANT` column is stored as text.

`local.bench.Edit` checks this: it changes rows, and copies each column of the test tables into a new table and compares them.

## SSH tunnel

Turn on SSH in the connection settings as for any other database. The URI keeps the address of the database as the SSH server sees it, and the plugin replaces it with the local end of the tunnel. Tested with MySQL and PostgreSQL, signing in to SSH with a key. The URI needs one server, with a port if the plugin does not know the usual one. A certificate check that compares the server's name fails through a tunnel, because the driver connects to `127.0.0.1`.

## Known gaps

- On Linux, the ADBC library that the plugin bundles needs the `libstdc++` of GCC 13 or later (`GLIBCXX_3.4.31`), as in Ubuntu 24.04 or Debian 13. On Ubuntu 22.04 it does not load, so the plugin cannot connect.
- An [SSH tunnel](#ssh-tunnel) works only for a URI with one server. The proxy settings do not work, as ADBC drivers do not use them: the connection fails with a message that says so.
- The SQL of the Data tab uses double-quoted names (backticks for MySQL, MariaDB, Databricks and Spark, brackets for SQL Server) and `LIMIT ... OFFSET` (`OFFSET ... FETCH` for SQL Server), so it does not work with custom drivers for databases that need another syntax.
- Filtering by a cell's value does not work for binary, list, struct and map columns, intervals, DuckDB `TIMETZ` and infinite dates, PostgreSQL `json` and `xml`, MySQL `JSON`, Redshift `SUPER`, SQL Server `TEXT`, `NTEXT`, `XML` and `SQL_VARIANT`, or Trino `CHAR` values that are padded with spaces. A condition typed into the filter bar in the database's own syntax does.
- Rows can be changed and imported only in DuckDB, SQLite, PostgreSQL, MySQL, MariaDB and SQL Server. In the other databases the Data tab is read-only and "Import Data" is off.
- Databricks views show as tables, because the driver does not tell them apart. "Driver properties" do not work together with a token, as the driver accepts no other options next to a URI.
- A single shared native connection is reused rather than a pool per session.
- A running SQLite query cannot be cancelled, because the SQLite ADBC driver does not implement cancel. DBeaver shows a warning, the query goes on until it finishes, and other queries on that connection wait for it. DuckDB queries can be cancelled.
- The same goes for DataFusion queries.
- Trino maps, rows and `TIME WITH TIME ZONE` show in the format of the driver's language, such as `map[a:1]`. If the Trino server goes down, a query may wait instead of failing.
- Redshift `GEOMETRY` values show as raw bytes. The tree also lists Redshift's own databases, such as `sys:internal`.
- DuckDB `UHUGEINT` values too large for a signed 128-bit integer show as wrong negative numbers, `TIMETZ` loses its offset, and `BIT`/`BIGNUM` show as raw bytes, because of how DuckDB exports them to Arrow.
- The PostgreSQL driver returns types without an Arrow equivalent in the server's binary format. The plugin converts `uuid`, `inet`, `cidr`, `macaddr`, `xml`, `bit`, `timetz`, `money` and the built-in range and multirange types (`tstzrange` in UTC). The others, such as `point`, `tsvector`, `jsonpath`, `pg_lsn`, `regclass`, arrays of ranges and your own range types, still show as raw bytes. Casting to `text` in the query shows them correctly.
- A MySQL `TIME` below 0 or from 24 hours on (such as `-01:30:00`) makes the whole query fail, because the driver cannot convert it. Casting to `char` in the query shows it. MySQL, MariaDB and SQL Server spatial values show as raw bytes.
- If a SQLite column changes type after the first batch of rows, the result is cut short, because the ADBC driver fixes column types from the first rows. DBeaver shows only the rows read before the error (2,048 of 3,000 in the test table), and a script in the SQL editor also shows a warning that the result is incomplete.

An earlier version of this list said the table editor column list was empty. It is not: the editor loads every column (`screenshots/table-editor.png` reports "11 items" for the 11 columns of `wide_100k`), but under Xvfb the rows were not painted. On a native macOS build the editor shows names, types and positions (`screenshots/table-editor-macos.png`).

## Prior art (DBeaver)

- [dbeaver/dbeaver#15535](https://github.com/dbeaver/dbeaver/issues/15535) — Flight SQL request (open)
- [dbeaver/dbeaver#42645](https://github.com/dbeaver/dbeaver/pull/42645) — Flight SQL JDBC driver (merged)
- [dbeaver/dbeaver#40508](https://github.com/dbeaver/dbeaver/pull/40508) — GizmoSQL (merged)
- [dbeaver/dbeaver#13033](https://github.com/dbeaver/dbeaver/issues/13033) — Arrow support discussion

There are no ADBC issues or PRs on dbeaver/dbeaver as of this prototype.

## License

Apache License 2.0. Plugin sources keep the DBeaver CE header (`Copyright (C) 2010-2026 DBeaver Corp and others`). This repository is a personal prototype and is not affiliated with DBeaver Corp.

The icon is the [ADBC logomark](https://arrow.apache.org/adbc/main/visual_identity.html) from [apache/arrow-adbc](https://github.com/apache/arrow-adbc) (Apache License 2.0), on a white background. ADBC and its logo are trademarks of The Apache Software Foundation. This project is not affiliated with or endorsed by it.
