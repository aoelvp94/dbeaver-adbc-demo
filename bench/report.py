# Usage: python report.py [results-dir]
#   results-dir defaults to "." (the Linux results); e.g. results/macos-arm64.
#   Reads <dir>/bench.jsonl, writes <dir>/bench.json and <dir>/table.md.
import json, os, platform, subprocess, sys

d = sys.argv[1] if len(sys.argv) > 1 else "."
rows = [json.loads(l) for l in open(os.path.join(d, "bench.jsonl"))]
mac = platform.system() == "Darwin"
ext = "dylib" if mac else "so"
host = {"os": platform.system(), "arch": platform.machine(), "cpus": str(os.cpu_count()), "kernel": platform.release()}
if mac:
    host["cpu"] = subprocess.check_output(["sysctl", "-n", "machdep.cpu.brand_string"]).decode().strip()
    host["mem_gb"] = round(int(subprocess.check_output(["sysctl", "-n", "hw.memsize"])) / 2**30)
meta = {
    "generated": subprocess.check_output(["date", "+%Y-%m-%d %H:%M %Z (UTC%z)"]).decode().strip(),
    "host": host,
    "jdk": "Temurin 21.0.13",
    "duckdb": {"jdbc": "org.duckdb:duckdb_jdbc:2.0.0.1", "adbc": f"libduckdb.{ext} v2.0.0 (duckdb_adbc_init)"},
    "sqlite": {"jdbc": "org.xerial:sqlite-jdbc:3.54.1.0", "adbc": "adbc-driver-sqlite 1.13.0 wheel (libadbc_driver_sqlite.so)"},
    "arrow_java": "adbc-driver-jni 0.25.0, arrow-vector 19.0.0, arrow-memory-unsafe",
    "jvm_flags": "-Xms2g -Xmx2g --add-opens=java.base/java.nio=ALL-UNNAMED",
    "rss_source": "/usr/bin/time -l (maximum resident set size)" if mac else "/proc/self/status VmHWM",
    "warmup_rounds": rows[0]["warmup"], "measured_rounds": len(rows[0]["times_ms"]),
}
json.dump({"meta": meta, "results": rows}, open(os.path.join(d, "bench.json"), "w"), indent=2)
modes = ["jdbc", "adbc-arrow", "adbc-rows", "adbc-dbeaver"]
idx = {(r["engine"], r["shape"], r["mode"]): r for r in rows}
out = []
for engine in ["duckdb", "sqlite"]:
    out.append(f"\n### {engine}\n")
    out.append("| shape | (a) JDBC row-by-row | (b) ADBC Arrow batches | (c) ADBC + Object[] rows | (c') ADBC via plugin DBCResultSet | (c')/(a) speedup |")
    out.append("|---|---|---|---|---|---|")
    for shape in ["narrow_1m", "wide_1m", "wide_100k"]:
        cells = []
        for m in modes:
            r = idx[(engine, shape, m)]
            cells.append(f"{r['median_ms']:.0f} ms · RSS {r['rss_peak_mb']:.0f} MB")
        a = idx[(engine, shape, "jdbc")]["median_ms"]; c = idx[(engine, shape, "adbc-dbeaver")]["median_ms"]
        out.append(f"| {shape} | " + " | ".join(cells) + f" | {a / c:.2f}x |")
open(os.path.join(d, "table.md"), "w").write("\n".join(out) + "\n")
print("\n".join(out))
