#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
JAVA="${JAVA_HOME:+$JAVA_HOME/bin/java}"
JAVA="${JAVA:-java}"
CP="out:$(cat cp-final.txt)"
WARMUP=${WARMUP:-2}
ROUNDS=${ROUNDS:-5}
: > bench.jsonl
for engine in duckdb sqlite; do
  for shape in narrow_1m wide_1m wide_100k; do
    for mode in jdbc adbc-arrow adbc-rows adbc-dbeaver; do
      $JAVA -Xms2g -Xmx2g --add-opens=java.base/java.nio=ALL-UNNAMED --enable-native-access=ALL-UNNAMED -cp "$CP" \
        local.bench.Bench "$engine" "$shape" "$mode" "$WARMUP" "$ROUNDS" data native 2>/dev/null | grep '^{' | tee -a bench.jsonl
    done
  done
done
