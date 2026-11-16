import json, platform, subprocess
rows = [json.loads(l) for l in open("bench.jsonl")]
meta = {
    "generated": subprocess.check_output(["date", "+%Y-%m-%d %H:%M %Z (UTC%z)"]).decode().strip(),
    "host": {"cpus": subprocess.check_output(["nproc"]).decode().strip(), "kernel": platform.release()},
    "jdk": "Temurin 21.0.13",
    "duckdb": {"jdbc": "org.duckdb:duckdb_jdbc:2.0.0.1", "adbc": "libduckdb.so v2.0.0 (duckdb_adbc_init)"},
    "sqlite": {"jdbc": "org.xerial:sqlite-jdbc:3.54.1.0", "adbc": "adbc-driver-sqlite 1.13.0 wheel (libadbc_driver_sqlite.so)"},
    "arrow_java": "adbc-driver-jni 0.25.0, arrow-vector 19.0.0, arrow-memory-unsafe",
    "jvm_flags": "-Xms2g -Xmx2g --add-opens=java.base/java.nio=ALL-UNNAMED",
    "warmup_rounds": rows[0]["warmup"], "measured_rounds": len(rows[0]["times_ms"]),
}
json.dump({"meta": meta, "results": rows}, open("bench.json", "w"), indent=2)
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
open("table.md", "w").write("\n".join(out) + "\n")
print("\n".join(out))
