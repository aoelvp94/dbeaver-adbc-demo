# For reviewers and their AI agents

This file is for anyone who wants to check the plugin, by hand or with an agent. [README.md](README.md) explains what the plugin does and what it does differently for each database.

## Set up (once)

Needs git, bash, Python 3.12 or later, Maven, JDK 21 for the first line and JDK 25 for the rest. The local databases need Docker; Trino and Spark take up to 4 GB of memory each. The first build downloads DBeaver's source code and libraries.

```bash
JAVA_HOME=<JDK 21> scripts/build-plugin.sh /tmp/dbeaver-build dist
export JAVA_HOME=<JDK 25>
```

Build again after a change in `plugin/`. The build uses `dbeaver-adbc-plugin.patch` and fails if it does not match `plugin/`.

## Test a database

```bash
python3 scripts/check-engine.py --list        # what each database needs
python3 scripts/check-engine.py postgresql    # one database
python3 scripts/check-engine.py local         # all the local ones, without mssql
```

| Database | Needs |
|---|---|
| `postgresql`, `mysql`, `mariadb`, `clickhouse`, `trino`, `spark`, `flightsql` | Docker |
| `mssql` (SQL Server) | Docker and `--accept-driver-license`: neither its driver nor the database is open source, and starting it accepts [Microsoft's terms](https://go.microsoft.com/fwlink/?LinkId=746388) |
| `datafusion` | nothing else |
| `bigquery`, `snowflake`, `databricks`, `redshift` | your own account, see below |
| DuckDB, SQLite | `bench/fetch-native.sh`, then `python3 scripts/check-release.py 26.3.1 dist/org.jkiss.dbeaver.ext.adbc.jar dist/org.jkiss.dbeaver.ext.adbc.ui.jar` |

The script installs the plugin in its own copy of DBeaver 26.3.1, downloads the ADBC driver and checks its SHA-256, starts the database, creates test tables, runs the checks and removes the database. It does not touch an installed DBeaver. Downloads and results stay in `dbeaver-ce-local/engines`, which git ignores.

It prints one `PASS` or `FAIL` line for each group of checks, with the details of a failure, and exits with status 1 if anything failed.

Tested on macOS arm64 only. It has drivers for Linux and Windows too, but was not tried there.

### Look at it in DBeaver

Add `--keep`. The database stays, and the script prints the command that opens DBeaver connected to it, and the one that removes it. On its first start DBeaver asks some questions, and connects after them.

### Cloud databases

These use your account. The script replaces and then drops a schema named `adbc_types`: do not run it where you have one of your own. An agent should ask before it uses an account, and should not ask for passwords or keys in the chat: set them in the terminal.

- **BigQuery** (the free sandbox is enough): `gcloud auth application-default login`, then `python3 scripts/check-engine.py bigquery --uri bigquery:///<project ID>`.
- **Snowflake** (a trial is enough): a database, a user with a [key pair](https://docs.snowflake.com/en/user-guide/key-pair-auth) and a role that can create schemas in it. Set `DBUSER` and `DBPROPERTY=adbc.snowflake.sql.client_option.jwt_private_key=<key file>`, then run with `--uri 'snowflake://<organization>-<account>/<database>?warehouse=<warehouse>&authenticator=SNOWFLAKE_JWT'`.
- **Databricks** (the Free Edition is enough): run with `--uri 'databricks://<server hostname>:443<HTTP path>'`. It opens the browser to sign in, unless `DBPASS` has an access token. It only reads.
- **Redshift** (AWS charges for it): set `DBUSER` and `DBPASS`, then run with `--uri redshift://<endpoint>:5439/<database>`. The driver is free to use but not open source, so the script asks for `--accept-driver-license`.

In this script, only BigQuery was run. Snowflake, Databricks and Redshift were tested before with the same checks, started by hand.

## Where things are

- `plugin/org.jkiss.dbeaver.ext.adbc/src/.../arrow/`: the connection, and Arrow values to Java. `model/`: DBeaver's side of it.
- `bench/src/local/bench/`: the checks. `Servers`, `Postgres`, `MySql`, `Databricks` and `Redshift` check queries: results that overlap, limits, cancelling, errors. `TableData` reads each table as the Data tab does, and filters each column by one of its values. `Edit` changes and imports rows in DuckDB, SQLite, PostgreSQL, MySQL, MariaDB and SQL Server.
- `bench/<database>.sql`: the test tables, with every type that the database has and the plugin was tried with.
- `scripts/drivers.json`: the driver versions, their addresses and SHA-256.

## Good to check in a review

- Values: compare what DBeaver shows with the database's own client, above all for types that are not in `bench/<database>.sql`.
- Two things at once on one connection: a query while another result is open, an export, or the navigator.
- What the README says was not tested.
