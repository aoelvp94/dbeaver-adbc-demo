#!/usr/bin/env bash
# Download the native ADBC drivers into ./native/ for the current platform (Linux or macOS, x86_64 or arm64; Windows x86_64 with Git Bash)
#   libduckdb.so | libduckdb.dylib | duckdb.dll   DuckDB 2.0.0 (entrypoint duckdb_adbc_init)
#   libadbc_driver_sqlite.so         from the adbc-driver-sqlite 1.13.0 wheel (named .so on every system)
set -euo pipefail
cd "$(dirname "$0")"
mkdir -p native
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT

DUCKDB_VER=${DUCKDB_VER:-2.0.0}
case "$(uname -s)" in
  Linux)  os=linux; duckdb=libduckdb.so;    wheel_os=manylinux ;;
  Darwin) os=osx;   duckdb=libduckdb.dylib; wheel_os=macosx ;;
  MINGW*|MSYS*) os=windows; duckdb=duckdb.dll; wheel_os=win ;;
  *) echo "unsupported OS: $(uname -s)" >&2; exit 1 ;;
esac
case "$(uname -m)" in
  x86_64)        arch=amd64; if [ "$os" = windows ]; then wheel_arch=win_amd64; else wheel_arch=x86_64; fi ;;
  arm64|aarch64) arch=arm64; if [ "$os" = osx ]; then wheel_arch=arm64; else wheel_arch=aarch64; fi ;;
  *) echo "unsupported architecture: $(uname -m)" >&2; exit 1 ;;
esac

echo "fetching $duckdb from DuckDB v${DUCKDB_VER} ($os-$arch)"
curl -fsSL -o "$tmp/duckdb.tar.gz" \
  "https://github.com/duckdb/duckdb/releases/download/v${DUCKDB_VER}/duckdb-shared-libs-$os-$arch.tar.gz"
mkdir "$tmp/duckdb"
tar xzf "$tmp/duckdb.tar.gz" -C "$tmp/duckdb"
cp -f "$tmp/duckdb/$duckdb" "native/$duckdb"

WHEEL_URL=$(curl -fsSL https://pypi.org/pypi/adbc-driver-sqlite/1.13.0/json \
  | python3 -c "import json,sys; files=json.load(sys.stdin)['urls'];
print(next(f['url'] for f in files if '$wheel_os' in f['filename'] and f['filename'].endswith('$wheel_arch.whl')))")
echo "fetching adbc-driver-sqlite 1.13.0 wheel"
curl -fsSL -o "$tmp/sqlite.whl" "$WHEEL_URL"
python3 -m zipfile -e "$tmp/sqlite.whl" "$tmp/wheel"
so=$(find "$tmp/wheel" -name 'libadbc_driver_sqlite*.so' | head -n1)
cp -f "$so" native/libadbc_driver_sqlite.so
ls -l "native/$duckdb" native/libadbc_driver_sqlite.so
