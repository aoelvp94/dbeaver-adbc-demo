#!/usr/bin/env python3
"""Run the plugin checks on a released DBeaver CE.

Usage: check-release.py <version> <plugin-jar> <ui-plugin-jar> [--work DIR] [--skip-app]

Downloads that DBeaver for this computer into the work directory, installs the two plugin jars there, and
  1. runs the harness checks for DuckDB and SQLite with DBeaver's own code, Java and Java options;
  2. starts DBeaver with an empty workspace and home folder, and waits until it connects to DuckDB and SQLite.
Needs a JDK 25 (JAVA_HOME) to compile the harness, bash, and the drivers from bench/fetch-native.sh.
The second part needs a display (xvfb-run on Linux).
"""
import argparse
import concurrent.futures
import glob
import hashlib
import json
import os
import platform
import re
import shutil
import subprocess
import sys
import tarfile
import time
import urllib.request
import zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
BENCH = os.path.join(ROOT, "bench")
SYSTEM = {"Darwin": "macos", "Linux": "linux", "Windows": "windows"}[platform.system()]
ARCH = {"arm64": "aarch64", "aarch64": "aarch64", "x86_64": "x86_64", "AMD64": "x86_64"}[platform.machine()]
EXE = ".exe" if SYSTEM == "windows" else ""

# SHA-256 of the files in https://github.com/dbeaver/dbeaver/releases
RELEASES = {
    ("26.0.0", "linux-aarch64.tar.gz"): "57ee652068c92ba48fbeb61d0208851443c1e989aef85015e3f9076332084c53",
    ("26.0.0", "linux-x86_64.tar.gz"): "4346b2a3a8aa767e94fea476ed23bf45735595a97c4f575b0b61f348c84cae97",
    ("26.0.0", "macos-aarch64.dmg"): "5b31d585a6dc2179e87625c1ff97c50aef7b61c3e26c1e8ddb59bfed3f3f6aaa",
    ("26.0.0", "windows-x86_64.zip"): "a3cfc7202c5cf1ab853809df572772979812eee1e209a798763cb5d1fae05102",
    ("26.3.1", "linux-aarch64.tar.gz"): "245634213d6278d4acd2f39a46b713a82171d42393cbbc35bc9a6ebc52f612ca",
    ("26.3.1", "linux-x86_64.tar.gz"): "3de6a4d26b847809701ba2c78bffb2691716b4ae73e8b59d9ad401462e465899",
    ("26.3.1", "macos-aarch64.dmg"): "e05a8c547893919976edf3b0db167d7d977befbf9af9a352cdb24ba4721e5552",
    ("26.3.1", "windows-x86_64.zip"): "e1042b54580d055ebfa45e838583f1ad7c93cb53dbb03a7ee482dbb5bf72ea12",
}
# The JDBC drivers that the harness creates its data with and compares against; versions as in bench/pom.xml
JDBC = [
    "org/duckdb/duckdb_jdbc/2.0.0.1/duckdb_jdbc-2.0.0.1.jar",
    "org/xerial/sqlite-jdbc/3.54.1.0/sqlite-jdbc-3.54.1.0.jar",
    "org/postgresql/postgresql/42.7.14/postgresql-42.7.14.jar",
]
DBEAVER_BUNDLES = [
    "org.jkiss.dbeaver.model", "org.jkiss.dbeaver.data.transfer", "org.jkiss.utils", "org.eclipse.equinox.common",
    "org.eclipse.equinox.app", "org.eclipse.equinox.preferences", "org.eclipse.core.runtime", "org.eclipse.osgi",
    "org.osgi.service.prefs", "com.google.gson",
]


def download(url, path, sha256=None):
    if not os.path.exists(path):
        print("downloading", url, flush=True)
        with urllib.request.urlopen(url, timeout=120) as r, open(path + ".part", "wb") as f:
            shutil.copyfileobj(r, f)
        os.replace(path + ".part", path)
    if sha256:
        with open(path, "rb") as f:
            actual = hashlib.sha256(f.read()).hexdigest()
        if actual != sha256:
            sys.exit(f"{path}: SHA-256 is {actual}, expected {sha256}")


def get_dbeaver(version, work):
    """Returns the folder to install into, the Eclipse folder and the program of a fresh DBeaver."""
    suffix = {"linux": f"linux-{ARCH}.tar.gz", "macos": f"macos-{ARCH}.dmg", "windows": f"windows-{ARCH}.zip"}[SYSTEM]
    sha256 = RELEASES.get((version, suffix)) or sys.exit(f"no known SHA-256 for DBeaver {version} {suffix}")
    name = f"dbeaver-ce-{version}-{suffix}"
    archive = os.path.join(work, name)
    download(f"https://github.com/dbeaver/dbeaver/releases/download/{version}/{name}", archive, sha256)
    target = os.path.join(work, "dbeaver-" + version)
    shutil.rmtree(target, ignore_errors=True)
    os.makedirs(target)
    if SYSTEM == "macos":
        mount = os.path.join(work, "mount")
        subprocess.run(["hdiutil", "attach", "-nobrowse", "-readonly", "-mountpoint", mount, archive],
                       check=True, input=b"Y\n", stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                       env={**os.environ, "PAGER": "cat"})
        try:
            subprocess.run(["cp", "-R", os.path.join(mount, "DBeaver.app"), target], check=True)
        finally:
            subprocess.run(["hdiutil", "detach", mount], check=False, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        app = os.path.join(target, "DBeaver.app")
        return app, os.path.join(app, "Contents", "Eclipse"), os.path.join(app, "Contents", "MacOS", "dbeaver")
    if SYSTEM == "linux":
        with tarfile.open(archive) as t:
            t.extractall(target, filter="data")
    else:
        with zipfile.ZipFile(archive) as z:
            z.extractall(target)
    app = os.path.join(target, "dbeaver")
    return app, app, os.path.join(app, "dbeaver" + EXE)


def one(pattern):
    found = glob.glob(pattern)
    if len(found) != 1:
        sys.exit(f"expected one {pattern}, found {found}")
    return found[0]


def unsigned_copy(jar, folder):
    """DBeaver signs only some jars. Eclipse loads them apart, but on one class path Java refuses the mix."""
    copy = os.path.join(folder, os.path.basename(jar))
    with zipfile.ZipFile(jar) as src, zipfile.ZipFile(copy, "w") as dst:
        for entry in src.infolist():
            if not re.fullmatch(r"META-INF/[^/]+\.(SF|RSA|DSA|EC)", entry.filename):
                dst.writestr(entry, src.read(entry))
    return copy


def harness_class_path(eclipse, work):
    jars = os.path.join(work, "jars")
    shutil.rmtree(jars, ignore_errors=True)
    os.makedirs(jars)
    plugins = os.path.join(eclipse, "plugins")
    result = []
    plugin = one(os.path.join(plugins, "org.jkiss.dbeaver.ext.adbc_*.jar"))
    result.append(unsigned_copy(plugin, jars))
    with zipfile.ZipFile(plugin) as z:
        for name in z.namelist():
            if re.fullmatch(r"lib/[^/]+\.jar", name):
                path = os.path.join(jars, os.path.basename(name))
                with open(path, "wb") as f:
                    f.write(z.read(name))
                result.append(path)
    for bundle in DBEAVER_BUNDLES:
        result.append(unsigned_copy(one(os.path.join(plugins, bundle + "_[0-9]*.jar")), jars))
    for path in JDBC:
        jar = os.path.join(work, os.path.basename(path))
        download("https://repo1.maven.org/maven2/" + path, jar)
        result.append(jar)
    return result


def dbeaver_java(eclipse):
    """DBeaver's own Java and the module options it starts with."""
    home = os.path.join(eclipse, "jre", "Contents", "Home") if SYSTEM == "macos" else os.path.join(eclipse, "jre")
    with open(os.path.join(eclipse, "dbeaver.ini")) as f:
        lines = f.read().split("-vmargs", 1)[1].split()
    return [os.path.join(home, "bin", "java" + EXE)] + [line for line in lines if line.startswith("--")]


def parity_result(text):
    """Which values differ between JDBC and ADBC; without sample values."""
    line = [x for x in text.splitlines() if x.startswith("{")][-1]
    return {t["table"]: [t.get("error"), t.get("jdbc_rows") == t.get("adbc_rows"),
                         {c["column"]: c["mismatches"] for c in t.get("columns", [])}]
            for t in json.loads(line)["tables"]}


def compile_harness(eclipse, work):
    """Returns the start of a command that runs a harness class with DBeaver's own code and Java."""
    class_path = harness_class_path(eclipse, work)
    out = os.path.join(work, "out")
    shutil.rmtree(out, ignore_errors=True)
    javac = os.path.join(os.environ["JAVA_HOME"], "bin", "javac" + EXE)
    subprocess.run([javac, "-nowarn", "-encoding", "UTF-8", "--release", "21", "-d", out, "-cp", os.pathsep.join(class_path)]
                   + sorted(glob.glob(os.path.join(BENCH, "src", "local", "bench", "*.java"))), check=True)
    java = dbeaver_java(eclipse) + ["-Dstdout.encoding=UTF-8", "-cp", os.pathsep.join([out] + class_path)]
    subprocess.run([java[0], "-version"], check=True)
    return java


def run_harness(eclipse, work):
    java = compile_harness(eclipse, work)
    data = os.path.join(work, "data")
    native = os.path.join(BENCH, "native")
    env = {**os.environ, "TZ": "UTC"}

    def run(name, *args):
        start = time.time()
        try:
            r = subprocess.run(java + ["-Duser.timezone=UTC", "local.bench." + name, *args], env=env, text=True,
                               encoding="utf-8", errors="replace", stdout=subprocess.PIPE, stderr=subprocess.STDOUT, timeout=300)
            return r.returncode, r.stdout, time.time() - start
        except subprocess.TimeoutExpired as e:
            output = e.stdout or b""
            return -1, (output if isinstance(output, str) else output.decode("utf-8", "replace")) + "\ntimeout", time.time() - start

    for name in ("Setup", "TypesSetup"):
        code, output, _ = run(name, data)
        if code:
            sys.exit(f"{name} failed:\n{output}")

    def engine(name):
        # one after the other: DuckDB does not let two processes open the same file
        results = []
        for check, extra in (("Concurrency", ()), ("IsolatedContext", ()), ("TableData", ()), ("Parity", ()), ("Parity", ("t_",)), ("Edit", ())):
            code, output, seconds = run(check, name, data, native, *extra)
            passed, detail = code == 0, output
            if check == "Parity" and passed:
                expected = os.path.join(BENCH, "results", "macos-arm64", f"parity-{'types-' if extra else ''}{name}.json")
                with open(expected, encoding="utf-8") as f:
                    want, got = parity_result(f.read()), parity_result(output)
                passed = got == want
                detail = "\n".join(f"{t}: expected {want.get(t)}, got {got.get(t)}"
                                   for t in sorted(want.keys() | got.keys()) if want.get(t) != got.get(t))
            results.append((passed, f"{check} {name} {' '.join(extra)}".strip(), seconds, detail,
                            len(re.findall("^PASS", output, re.M))))
        return results

    failed = False
    with concurrent.futures.ThreadPoolExecutor() as pool:
        for results in pool.map(engine, ("duckdb", "sqlite")):
            for passed, name, seconds, detail, count in results:
                print(f"{'PASS' if passed else 'FAIL'} {name} ({count} checks, {seconds:.0f} s)" if count
                      else f"{'PASS' if passed else 'FAIL'} {name} ({seconds:.0f} s)")
                if not passed:
                    failed = True
                    print(detail[-6000:])
    return not failed


def run_app(eclipse, program, work, engine):
    """Starts DBeaver and waits for its log to say that it connected through the plugin."""
    home = os.path.join(work, "home-" + engine)
    workspace = os.path.join(work, "workspace-" + engine)
    for folder in (home, workspace):
        shutil.rmtree(folder, ignore_errors=True)
        os.makedirs(folder)
    env = {**os.environ, "HOME": home, "APPDATA": os.path.join(home, "AppData")}
    # The answers to the questions of the first start, in the place where each system looks for them
    settings = {"macos": os.path.join(home, "Library", "DBeaverData"), "linux": os.path.join(home, ".local", "share", "DBeaverData"),
                "windows": os.path.join(home, "AppData", "DBeaverData")}[SYSTEM]
    os.makedirs(os.path.join(settings, "settings"))
    with open(os.path.join(settings, "settings", "product-config.json"), "w") as f:
        json.dump({"features": {n: {"enabled": True} for n in ("ai", "commercial-drivers", "datadam", "dashboards")}}, f)
    ini = os.path.join(eclipse, "dbeaver.ini")
    with open(ini) as f:
        lines = [x for x in f.read().splitlines() if not x.startswith("-Duser.home=")]
    with open(ini, "w") as f:
        f.write("\n".join(lines + ["-Duser.home=" + home]) + "\n")

    library = {"duckdb": {"macos": "libduckdb.dylib", "linux": "libduckdb.so", "windows": "duckdb.dll"}[SYSTEM],
               "sqlite": "libadbc_driver_sqlite.so"}[engine]
    connection = "|".join([f"driver=adbc_{engine}", "name=check", "database=" + os.path.join(work, "data", "bench." + engine),
                           "prop.adbc.driver=" + os.path.join(BENCH, "native", library), "connect=true"])
    log = os.path.join(workspace, ".metadata", "dbeaver-debug.log")
    console = os.path.join(work, f"console-{engine}.txt")
    start = time.time()
    with open(console, "w") as f:
        process = subprocess.Popen([program, "-data", workspace, "-nosplash", "-con", connection], env=env, stdout=f, stderr=f)
    text = ""
    connected = False
    try:
        while time.time() - start < 120 and not connected:
            time.sleep(1)
            if os.path.exists(log):
                with open(log, encoding="utf-8", errors="replace") as f:
                    text = f.read()
                # DBeaver 26.0 and 26.3 word this differently
                connected = re.search(r"Connected (\(|to a datasource: id=')adbc_" + engine, text) is not None
            if process.poll() is not None and not connected:
                break
    finally:
        if process.poll() is None:
            process.terminate()
            try:
                process.wait(20)
            except subprocess.TimeoutExpired:
                process.kill()
    print(f"{'PASS' if connected else 'FAIL'} DBeaver connects to {engine} ({time.time() - start:.0f} s)", flush=True)
    if not connected:
        with open(console, errors="replace") as f:
            print("--- log\n" + text[-5000:] + "\n--- console\n" + f.read()[-3000:])
    return connected


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("version")
    parser.add_argument("plugin")
    parser.add_argument("ui_plugin")
    parser.add_argument("--work", default=os.path.join(ROOT, "dbeaver-ce-local", "check"))
    parser.add_argument("--skip-app", action="store_true")
    args = parser.parse_args()
    work = os.path.abspath(args.work)
    os.makedirs(work, exist_ok=True)
    app, eclipse, program = get_dbeaver(args.version, work)
    bash = shutil.which("bash")  # by PATH: Windows would start the one in System32, which is for Linux distributions
    for jar in (args.plugin, args.ui_plugin):
        subprocess.run([bash, "scripts/install-plugin.sh", os.path.abspath(jar).replace("\\", "/"), app.replace("\\", "/")],
                       check=True, cwd=ROOT)
    passed = run_harness(eclipse, work)
    if not args.skip_app:
        for engine in ("duckdb", "sqlite"):
            passed = run_app(eclipse, program, work, engine) and passed
    sys.exit(0 if passed else 1)


if __name__ == "__main__":
    main()
