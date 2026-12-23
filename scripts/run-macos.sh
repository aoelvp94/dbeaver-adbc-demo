#!/usr/bin/env bash
# Launch a locally built DBeaver.app with the ADBC plugin and an isolated workspace.
# Usage: run-macos.sh <DBeaver.app> <duckdb|sqlite> <database-file> [workspace-dir]
# Only one DBeaver can hold a workspace: quit the running one before launching another engine
# (a second launch on the same workspace waits instead of handing the connection over).
# The separate workspace keeps this build away from ~/Library/DBeaverData, which installed DBeaver copies share.
set -euo pipefail
cd "$(dirname "$0")/.."
abs() { echo "$(cd "$(dirname "$1")" && pwd)/$(basename "$1")"; }
APP=$(abs "${1:?DBeaver.app}")
ENGINE=${2:?duckdb or sqlite}
DB=$(abs "${3:?database file}")
WORKSPACE=${4:-$PWD/dbeaver-ce-local/workspace}
case "$ENGINE" in
  duckdb) LIB=$PWD/bench/native/libduckdb.dylib ;;
  sqlite) LIB=$PWD/bench/native/libadbc_driver_sqlite.so ;;
  *) echo "unknown engine: $ENGINE" >&2; exit 1 ;;
esac
[ -f "$LIB" ] || { echo "missing $LIB; run bench/fetch-native.sh" >&2; exit 1; }
VM=()
if [ -n "${JAVA_HOME:-}" ]; then VM=(-vm "$JAVA_HOME/lib/libjli.dylib"); fi
mkdir -p "$WORKSPACE"
exec "$APP/Contents/MacOS/dbeaver" ${VM[@]+"${VM[@]}"} -data "$WORKSPACE" \
  -con "driver=adbc_$ENGINE|name=$ENGINE via ADBC|database=$DB|prop.adbc.driver=$LIB|connect=true|openConsole=true"
