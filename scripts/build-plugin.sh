#!/usr/bin/env bash
# Build the two plugin jars against the DBeaver commit that the patch is made for.
# Usage: build-plugin.sh <work-dir> <output-dir>
# Clones DBeaver and its two sibling repositories into <work-dir>. Needs JDK 21 (JAVA_HOME), Maven and git.
set -euo pipefail
WORK=${1:?work directory}
mkdir -p "$WORK" "${2:?output directory}"
WORK=$(cd "$WORK" && pwd)
OUT=$(cd "$2" && pwd)
ROOT=$(cd "$(dirname "$0")/.." && pwd)

clone() { # name commit
  git init -q "$WORK/$1"
  git -C "$WORK/$1" fetch -q --depth 1 "https://github.com/dbeaver/$1.git" "$2"
  git -C "$WORK/$1" checkout -q --force --detach FETCH_HEAD
  git -C "$WORK/$1" clean -q -fd plugins 2>/dev/null || true
}
clone dbeaver d1c64bacdd0b57e30020b60376f62da78e2e521b
clone dbeaver-common c50a1fad8ff110b5dc0835e8d7f710454370edd5
clone datadam-api 652de694dc0b43d4e2bbb732ae7cb7a580b3b96d

git -C "$WORK/dbeaver" apply "$ROOT/dbeaver-adbc-plugin.patch"
P=org.jkiss.dbeaver.ext.adbc
cp -R "$ROOT/plugin/$P/icons" "$WORK/dbeaver/plugins/$P/"
# the patch must hold the same sources as plugin/
diff -r -x lib -x target "$ROOT/plugin/$P" "$WORK/dbeaver/plugins/$P"
diff -r -x target "$ROOT/plugin/$P.ui" "$WORK/dbeaver/plugins/$P.ui"
"$ROOT/scripts/fetch-plugin-libs.sh" "$WORK/dbeaver/plugins/$P/lib"

D=:org.jkiss.dbeaver
mvn -f "$WORK/dbeaver/product/aggregate/pom.xml" -B -ntp -T3 -DskipTests \
  -pl ":org.jkiss.utils,$D.model,$D.model.nio,$D.model.rcp,$D.registry,$D.ui,$D.ui.navigator,$D.ui.editors.base,$D.ui.editors.connection,$D.ext.adbc,$D.ext.adbc.ui" \
  package
for p in $P $P.ui; do cp "$WORK/dbeaver/plugins/$p/target/$p-1.0.0-SNAPSHOT.jar" "$OUT/$p.jar"; done
ls -l "$OUT"
