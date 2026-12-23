#!/usr/bin/env bash
# Run every engine/shape/mode combination in a fresh JVM and append one JSON line each to $OUT.
# OUT defaults to bench.jsonl (the Linux results); use e.g. OUT=results/macos-arm64/bench.jsonl elsewhere.
# On macOS there is no /proc, so peak RSS comes from "/usr/bin/time -l" (maximum resident set size).
set -euo pipefail
cd "$(dirname "$0")"
JAVA="${JAVA_HOME:+$JAVA_HOME/bin/java}"
JAVA="${JAVA:-java}"
CP="out:$(cat cp-final.txt)"
WARMUP=${WARMUP:-2}
ROUNDS=${ROUNDS:-5}
OUT=${OUT:-bench.jsonl}
mkdir -p "$(dirname "$OUT")"
: > "$OUT"
err=$(mktemp)
trap 'rm -f "$err"' EXIT
for engine in duckdb sqlite; do
  for shape in narrow_1m wide_1m wide_100k; do
    for mode in jdbc adbc-arrow adbc-rows adbc-dbeaver; do
      cmd=("$JAVA" -Xms2g -Xmx2g --add-opens=java.base/java.nio=ALL-UNNAMED --enable-native-access=ALL-UNNAMED -cp "$CP"
        local.bench.Bench "$engine" "$shape" "$mode" "$WARMUP" "$ROUNDS" data native)
      if [ "$(uname -s)" = Darwin ]; then
        line=$(/usr/bin/time -l "${cmd[@]}" 2>"$err" | grep '^{')
        rss=$(awk '/maximum resident set size/ {print $1}' "$err")
        line=$(python3 -c 'import json,sys; r=json.loads(sys.argv[1]); r["rss_peak_mb"]=round(int(sys.argv[2])/1048576,1); print(json.dumps(r,separators=(",",":")))' "$line" "$rss")
      else
        line=$("${cmd[@]}" 2>/dev/null | grep '^{')
      fi
      echo "$line" | tee -a "$OUT"
    done
  done
done
