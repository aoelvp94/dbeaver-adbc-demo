#!/usr/bin/env python3
"""Try the plugin with a database, in one command.

Usage: check-engine.py ENGINE... [--keep] [--release 26.3.1] [--work DIR]
       check-engine.py CLOUD_ENGINE --uri URI [--keep]
       check-engine.py --list

For the local engines it needs only Docker (DataFusion needs nothing). It
  1. installs the plugin jars of dist/ in a fresh copy of a released DBeaver, in the work directory;
  2. downloads the ADBC driver for this computer and checks its SHA-256 (scripts/drivers.json);
  3. starts the database in a container that only this computer can reach, with a random password;
  4. creates the test tables of bench/ENGINE.sql, and runs the harness checks with DBeaver's own code and Java;
  5. removes the container. With --keep it stays, and the script says how to open it in DBeaver.
A cloud engine uses your own account. The script creates the schema adbc_types there and drops it at the end.
Exits with status 1 if any check fails. Needs a JDK 25 (JAVA_HOME), bash and the jars from scripts/build-plugin.sh.
"""
import argparse
import concurrent.futures
import hashlib
import importlib.util
import json
import os
import re
import secrets
import shutil
import subprocess
import sys
import tarfile
import time

spec = importlib.util.spec_from_file_location("check_release", os.path.join(os.path.dirname(os.path.abspath(__file__)), "check-release.py"))
release = importlib.util.module_from_spec(spec)
spec.loader.exec_module(release)
ROOT, BENCH = release.ROOT, release.BENCH

SPARK = ('cd /tmp && export SPARK_NO_DAEMONIZE=1 && exec /opt/spark/sbin/start-connect-server.sh --master "local[2]" --driver-memory 2g '
         '--conf spark.ui.enabled=false --conf spark.sql.warehouse.dir=/tmp/warehouse')
SQLCMD = '/opt/mssql-tools18/bin/sqlcmd -C -S localhost -U sa -P "$MSSQL_SA_PASSWORD" -b'
# Trino takes 80% of the memory for itself, which is too much for a small container
TRINO = ["/usr/lib/trino/bin/launcher", "run", "--etc-dir", "/etc/trino", "-J-XX:InitialRAMPercentage=50", "-J-XX:MaxRAMPercentage=50"]

# {p} is the password, {port} the port on this computer and {lib} the driver library.
# ready: a command in the container that works once the server does, or a text of its log. load: reads the SQL file.
# (ClickHouse and Trino have no shell in their image.)
# checks: harness classes and their arguments, see bench/src/local/bench.
LOCAL = {
    "postgresql": dict(
        image="postgres:17", port=5432, memory="1g", env=["POSTGRES_PASSWORD={p}", "POSTGRES_DB=demo"], user="postgres",
        ready=["pg_isready", "-h", "127.0.0.1", "-U", "postgres"], uri="postgresql://127.0.0.1:{port}/demo", connection="adbc_custom",
        checks=[["Postgres", "{lib}", "{uri}"], ["TableData", "postgres", "{lib}", "{uri}", "adbc_types", "postgres.sql"],
                ["Edit", "postgres", "{lib}", "{uri}", "postgres.sql"]]),
    "mysql": dict(
        image="mysql:8.4", port=3306, memory="2g", env=["MYSQL_ROOT_PASSWORD={p}", "MYSQL_DATABASE=demo"], user="root",
        ready=["sh", "-c", 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -h127.0.0.1 -uroot -e "SELECT 1"'], uri="mysql://127.0.0.1:{port}/demo",
        load=("mysql.sql", ["sh", "-c", 'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql -uroot']),
        checks=[["MySql", "{lib}", "{uri}"], ["TableData", "mysql", "{lib}", "{uri}"], ["Edit", "mysql", "{lib}", "{uri}"]]),
    "mariadb": dict(
        image="mariadb:11.4", port=3306, memory="1g", env=["MARIADB_ROOT_PASSWORD={p}", "MARIADB_DATABASE=demo"], user="root",
        ready=["sh", "-c", 'MYSQL_PWD="$MARIADB_ROOT_PASSWORD" mariadb -h127.0.0.1 -uroot -e "SELECT 1"'], uri="mariadb://127.0.0.1:{port}/demo",
        load=("mysql.sql", ["sh", "-c", 'MYSQL_PWD="$MARIADB_ROOT_PASSWORD" mariadb -uroot']),
        checks=[["MySql", "{lib}", "{uri}"], ["TableData", "mysql", "{lib}", "{uri}"], ["Edit", "mysql", "{lib}", "{uri}"]]),
    # Starting the image accepts Microsoft's terms for it. There is none for ARM
    "mssql": dict(
        image="mcr.microsoft.com/mssql/server:2022-latest", port=1433, memory="3g", platform="linux/amd64", licensed=True,
        env=["ACCEPT_EULA=Y", "MSSQL_PID=Developer", "MSSQL_SA_PASSWORD={p}"], user="sa",
        ready=["sh", "-c", SQLCMD + ' -Q "SELECT 1"'], uri="mssql://127.0.0.1:{port}?database=adbc_types",
        load=("mssql.sql", ["sh", "-c", SQLCMD + " -I -f 65001"]),
        checks=[["Servers", "mssql", "{lib}", "{uri}"], ["TableData", "mssql", "{lib}", "{uri}"], ["Edit", "mssql", "{lib}", "{uri}"]]),
    "clickhouse": dict(
        image="clickhouse/clickhouse-server:26.12", port=8123, memory="2g", env=["CLICKHOUSE_USER=tester", "CLICKHOUSE_PASSWORD={p}"], user="tester",
        ready=["clickhouse-client", "-q", "SELECT 1"], uri="http://127.0.0.1:{port}/",
        load=("clickhouse.sql", ["clickhouse-client", "--multiquery"]),
        checks=[["Servers", "clickhouse", "{lib}", "{uri}"], ["TableData", "server", "{lib}", "{uri}"]]),
    "trino": dict(
        image="trinodb/trino:484", port=8080, memory="4g", command=TRINO, user="", uri="trino://tester@127.0.0.1:{port}/memory?SSL=false",
        ready=["trino", "--execute", "SELECT 1"], load=("trino.sql", ["trino"]),
        checks=[["Servers", "trino", "{lib}", "{uri}"], ["TableData", "server", "{lib}", "{uri}", "default"]]),
    "spark": dict(
        image="apache/spark:4.3.0", port=15002, memory="4g", command=["bash", "-c", SPARK], user="",
        ready="Spark Connect server started", uri="spark://127.0.0.1:{port}?api=connect&auth_type=none&tls=false",
        checks=[["Servers", "spark", "{lib}", "{uri}"], ["TableData", "server", "{lib}", "{uri}", "adbc_types", "spark.sql"]]),
    "flightsql": dict(
        image="gizmodata/gizmosql:v1.42.5-slim", port=31337, memory="2g", env=["TLS_ENABLED=0", "GIZMOSQL_USERNAME=tester", "GIZMOSQL_PASSWORD={p}"], user="tester",
        ready="server - started", uri="flightsql://127.0.0.1:{port}?transport=tcp",
        checks=[["Servers", "gizmosql", "{lib}", "{uri}"], ["TableData", "server", "{lib}", "{uri}", "adbc_types", "gizmosql.sql"]]),
    "datafusion": dict(
        uri="", user="", checks=[["Servers", "datafusion", "{lib}", "{uri}"], ["TableData", "server", "{lib}", "{uri}", "public", "datafusion.sql"]]),
}
# These need --uri, and the login in DBUSER, DBPASS or DBPROPERTY (a driver property, as name=value).
CLOUD = {
    "bigquery": dict(
        help="--uri bigquery:///PROJECT, after `gcloud auth application-default login`. The free sandbox is enough.",
        drop="DROP SCHEMA IF EXISTS adbc_types CASCADE",
        checks=[["Servers", "bigquery", "{lib}", "{uri}"], ["TableData", "server", "{lib}", "{uri}", "adbc_types", "bigquery.sql"]]),
    "snowflake": dict(
        help="--uri 'snowflake://ORG-ACCOUNT/DATABASE?warehouse=WAREHOUSE&authenticator=SNOWFLAKE_JWT', with DBUSER and "
             "DBPROPERTY=adbc.snowflake.sql.client_option.jwt_private_key=KEY_FILE. A trial account is enough. The database must exist.",
        drop='DROP SCHEMA IF EXISTS "adbc_types"',
        checks=[["Servers", "snowflake", "{lib}", "{uri}"], ["TableData", "server", "{lib}", "{uri}", "adbc_types", "snowflake.sql"]]),
    "databricks": dict(
        help="--uri 'databricks://HOST:443HTTP_PATH', with an access token in DBPASS, or without one to sign in with the browser. "
             "The Free Edition is enough. Only reads.",
        checks=[["Databricks", "{lib}", "{uri}"]]),
    "redshift": dict(
        help="--uri redshift://ENDPOINT:5439/DATABASE, with DBUSER and DBPASS. AWS charges for it. The driver is not open source: "
             "read its licence, and add --accept-driver-license.",
        drop="DROP SCHEMA IF EXISTS adbc_types CASCADE",
        checks=[["Redshift", "{lib}", "{uri}"], ["TableData", "server", "{lib}", "{uri}", "adbc_types", "redshift.sql"]]),
}
ARCHS = {"aarch64": "arm64", "x86_64": "amd64"}


def get_driver(engine, work, accept):
    """Downloads the driver and returns its library."""
    with open(os.path.join(ROOT, "scripts", "drivers.json")) as f:
        driver = json.load(f)[engine]
    if driver["license"].startswith("LicenseRef") and not accept:
        sys.exit(f"The {engine} driver is not open source ({driver['license']}). Read its licence at https://docs.adbc-drivers.org/drivers/{engine}/ "
                 "and add --accept-driver-license if you agree.")
    system = f"{release.SYSTEM}_{ARCHS[release.ARCH]}"
    file = driver["files"].get(system) or sys.exit(f"there is no {engine} driver {driver['version']} for {system}")
    folder = os.path.join(work, "drivers", f"{engine}-{driver['version']}")
    os.makedirs(folder, exist_ok=True)
    archive = os.path.join(folder, os.path.basename(file["url"]))
    release.download(file["url"], archive, file["sha256"])
    with tarfile.open(archive) as t:
        t.extractall(folder, filter="data")
    names = [n for n in os.listdir(folder) if n.endswith((".so", ".dylib", ".dll"))]
    if len(names) != 1:
        sys.exit(f"expected one library in {folder}, found {names}")
    return os.path.join(folder, names[0])


def get_harness(version, work):
    """Installs the plugin in DBeaver and compiles the harness, unless this was done with the same files."""
    jars = [os.path.join(ROOT, "dist", f"org.jkiss.dbeaver.ext.adbc{x}.jar") for x in ("", ".ui")]
    if not all(map(os.path.exists, jars)):
        sys.exit(f'The plugin is not built. With JDK 21 in JAVA_HOME, run: scripts/build-plugin.sh "{work}/build" dist')
    if not os.path.exists(os.path.join(os.environ.get("JAVA_HOME", ""), "bin", "javac" + release.EXE)):
        sys.exit("JAVA_HOME must be a JDK 25")
    digest = hashlib.sha256(version.encode())
    sources = os.path.join(BENCH, "src", "local", "bench")
    for path in jars + [os.path.join(sources, n) for n in sorted(os.listdir(sources))]:
        with open(path, "rb") as f:
            digest.update(f.read())
    state = os.path.join(work, "engines.json")
    if os.path.exists(state):
        with open(state) as f:
            old = json.load(f)
        if old["digest"] == digest.hexdigest() and os.path.exists(old["program"]):
            return old["java"], old["program"]
        os.remove(state)
    app, eclipse, program = release.get_dbeaver(version, work)
    for jar in jars:
        subprocess.run([shutil.which("bash"), "scripts/install-plugin.sh", jar.replace("\\", "/"), app.replace("\\", "/")], check=True, cwd=ROOT)
    java = release.compile_harness(eclipse, work)
    with open(state, "w") as f:
        json.dump({"digest": digest.hexdigest(), "java": java, "program": program}, f)
    return java, program


def docker(*args, **kwargs):
    return subprocess.run(["docker", *args], text=True, encoding="utf-8", errors="replace", stdout=subprocess.PIPE, stderr=subprocess.STDOUT, **kwargs)


def start(name, db, password):
    """Starts the container, waits for the server, creates the tables and returns the port."""
    args = ["run", "-d", "--name", name, "--memory", db["memory"], "-p", f"127.0.0.1::{db['port']}"]
    if "platform" in db:
        args += ["--platform", db["platform"]]
    env = {**os.environ}
    for item in db.get("env", []):  # by name, so that the password is not in the list of processes
        key, value = item.format(p=password).split("=", 1)
        env[key] = value
        args += ["-e", key]
    command = db.get("command")
    if command:
        args += ["--entrypoint", command[0]]
    r = docker(*args, db["image"], *(command or [])[1:], env=env)
    if r.returncode:
        sys.exit(r.stdout)
    end = time.time() + 180
    while True:
        if isinstance(db["ready"], str):
            ready = db["ready"] in docker("logs", name).stdout
        else:
            ready = docker("exec", name, *db["ready"]).returncode == 0
        if ready:
            break
        if time.time() > end or docker("inspect", "-f", "{{.State.Running}}", name).stdout.strip() != "true":
            sys.exit(f"{db['image']} did not start:\n" + docker("logs", "--tail", "40", name).stdout)
        time.sleep(1)
    if "load" in db:
        file, client = db["load"]
        with open(os.path.join(BENCH, file), encoding="utf-8") as f:
            r = docker("exec", "-i", name, *client, input=f.read())
        if r.returncode:
            sys.exit(f"{file} failed:\n{r.stdout[-3000:]}")
    return re.search(r":(\d+)\s*$", docker("port", name, str(db["port"])).stdout.splitlines()[0]).group(1)


def run_checks(engine, java, checks, env):
    def run(check):
        begin = time.time()
        args = [os.path.join(BENCH, a) if a.endswith(".sql") else a for a in check[1:]]
        try:
            r = subprocess.run(java + ["-Duser.timezone=UTC", "local.bench." + check[0], *args], env={**env, "TZ": "UTC"}, text=True, encoding="utf-8",
                               errors="replace", stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=600)
            return r.returncode, r.stdout, time.time() - begin
        except subprocess.TimeoutExpired as e:
            output = e.stdout or b""
            return -1, (output if isinstance(output, str) else output.decode("utf-8", "replace")) + "\ntimeout", time.time() - begin

    passed = True
    with concurrent.futures.ThreadPoolExecutor() as pool:
        for check, (code, output, seconds) in zip(checks, pool.map(run, checks)):
            count = len(re.findall("^PASS", output, re.M))
            ok = code == 0 and count > 0
            passed = passed and ok
            print(f"{'PASS' if ok else 'FAIL'} {engine} {check[0]} ({count} checks, {seconds:.0f} s)", flush=True)
            if not ok:
                print("\n".join(x for x in output.splitlines() if "SLF4J" not in x)[-6000:], flush=True)
    return passed


def check_engine(engine, args, work, java, program):
    db = LOCAL.get(engine) or CLOUD[engine]
    lib = get_driver(engine, work, args.accept_driver_license)
    env = {**os.environ}
    name = f"adbc-check-{engine}-{os.getpid()}"
    password = "Aa1" + secrets.token_hex(12)  # SQL Server wants three kinds of characters
    uri = args.uri or ""
    try:
        if "image" in db:
            print(f"starting {db['image']}", flush=True)
            uri = db["uri"].format(port=start(name, db, password))
        if engine in LOCAL:
            env = {k: v for k, v in env.items() if k not in ("DBUSER", "DBPASS", "DBPROPERTY")}
            if db["user"]:
                env.update(DBUSER=db["user"], DBPASS=password)
        checks = [[a.replace("{lib}", lib).replace("{uri}", uri) for a in c] for c in db["checks"]]
        # The others read the list of all tables, which fails if Edit drops one at that moment
        passed = run_checks(engine, java, [c for c in checks if c[0] != "Edit"], env)
        passed = run_checks(engine, java, [c for c in checks if c[0] == "Edit"], env) and passed
    finally:
        if "image" in db and not args.keep:
            docker("rm", "-f", "-v", name)
        elif "drop" in db and not args.keep:
            r = subprocess.run(java + ["local.bench.Sql", lib, uri, db["drop"]], env=env, text=True, stdout=subprocess.PIPE, stderr=subprocess.STDOUT)
            print("dropped the schema adbc_types" if r.returncode == 0 else "could not drop the schema adbc_types:\n" + r.stdout[-2000:], flush=True)
    if args.keep and engine in LOCAL:
        connection = f"driver={db.get('connection', 'adbc_' + engine)}|name={engine}|database={uri}|prop.adbc.driver={lib}|connect=true|openConsole=true"
        if db["user"]:
            connection += f"|user={db['user']}|password={password}"
        print(f"\nTo try it in DBeaver:\n  \"{program}\" -data \"{os.path.join(work, 'workspace-' + engine)}\" -con \"{connection}\"")
        if "image" in db:
            print(f"To remove the database:\n  docker rm -f -v {name}")
    return passed


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("engines", nargs="*", metavar="ENGINE", help=", ".join([*LOCAL, *CLOUD]) + ", or local for all of the local ones (mssql only with --accept-driver-license)")
    parser.add_argument("--list", action="store_true", help="what each engine needs")
    parser.add_argument("--uri", help="the address, for a cloud engine")
    parser.add_argument("--keep", action="store_true", help="leave the database or the schema adbc_types there")
    parser.add_argument("--accept-driver-license", action="store_true")
    parser.add_argument("--release", default="26.3.1", help="the DBeaver version (26.0.0 or 26.3.1)")
    parser.add_argument("--work", default=os.path.join(ROOT, "dbeaver-ce-local", "engines"))
    args = parser.parse_args()
    if args.list or not args.engines:
        print("duckdb, sqlite: scripts/check-release.py")
        for engine, db in LOCAL.items():
            print(f"{engine}: {'Docker, ' + db['image'] if 'image' in db else 'nothing else'}{', and --accept-driver-license, as neither its driver nor the database is open source' if 'licensed' in db else ''}")
        for engine, db in CLOUD.items():
            print(f"{engine}: {db['help']}")
        return
    engines = [e for x in args.engines for e in ([n for n in LOCAL if args.accept_driver_license or "licensed" not in LOCAL[n]] if x == "local" else [x])]
    for engine in engines:
        if engine not in LOCAL and engine not in CLOUD:
            parser.error(f"unknown engine {engine}")
        if engine in CLOUD and (not args.uri or len(engines) > 1):
            sys.exit(f"{engine}, on its own: {CLOUD[engine]['help']}")
    if args.uri and engines[0] in LOCAL:
        parser.error("--uri is for the cloud engines")
    if any("image" in LOCAL.get(e, {}) for e in engines) and (not shutil.which("docker") or docker("info").returncode):
        sys.exit("Docker is not running")
    work = os.path.abspath(args.work)
    os.makedirs(work, exist_ok=True)
    java, program = get_harness(args.release, work)
    results = {}
    for engine in engines:  # one after the other, for computers with little memory
        try:
            results[engine] = check_engine(engine, args, work, java, program)
        except SystemExit as e:
            print(e.code, flush=True)
            results[engine] = False
    print("\n" + "\n".join(f"{'PASS' if ok else 'FAIL'} {engine}" for engine, ok in results.items()))
    sys.exit(0 if all(results.values()) else 1)


if __name__ == "__main__":
    main()
