#!/usr/bin/env bash
# Download the native ADBC drivers used by the benchmark into ./native/
#   libduckdb.so          DuckDB (entrypoint duckdb_adbc_init); prefers 2.0.0
#   libadbc_driver_sqlite.so  from the adbc-driver-sqlite 1.13.0 manylinux wheel
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p native
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

DUCKDB_VER=${DUCKDB_VER:-2.0.0}
if ! curl -fsSIL "https://github.com/duckdb/duckdb/releases/download/v${DUCKDB_VER}/libduckdb-linux-amd64.zip" >/dev/null 2>&1; then
  DUCKDB_VER=${DUCKDB_FALLBACK_VER:-1.4.2}
fi
echo "fetching libduckdb.so from DuckDB v${DUCKDB_VER}"
curl -fsSL -o "$tmp/duckdb.zip" "https://github.com/duckdb/duckdb/releases/download/v${DUCKDB_VER}/libduckdb-linux-amd64.zip"
unzip -qo "$tmp/duckdb.zip" -d "$tmp/duckdb"
cp -f "$tmp/duckdb/libduckdb.so" native/libduckdb.so

WHEEL_URL=$(curl -fsSL https://pypi.org/pypi/adbc-driver-sqlite/1.13.0/json \
  | python3 -c "import json,sys; files=json.load(sys.stdin)['urls'];
print(next(f['url'] for f in files if 'manylinux' in f['filename'] and 'x86_64' in f['filename'] and f['filename'].endswith('.whl')))")
echo "fetching adbc-driver-sqlite 1.13.0 wheel"
curl -fsSL -o "$tmp/sqlite.whl" "$WHEEL_URL"
unzip -qo "$tmp/wheel" 2>/dev/null || true
unzip -qo "$tmp/sqlite.whl" -d "$tmp/wheel"
so=$(find "$tmp/wheel" -name 'libadbc_driver_sqlite*.so' | head -n1)
cp -f "$so" native/libadbc_driver_sqlite.so
ls -l native/libduckdb.so native/libadbc_driver_sqlite.so
