#!/usr/bin/env bash
# Copy a built plugin jar (org.jkiss.dbeaver.ext.adbc or org.jkiss.dbeaver.ext.adbc.ui) into a DBeaver CE product and register it in bundles.info.
# Usage: install-plugin.sh <plugin-jar> <dbeaver-ce-product-dir | DBeaver.app>
set -euo pipefail
J=${1:?plugin jar}
PROD=${2:?DBeaver CE product directory}
# macOS bundles keep the Eclipse product under Contents/Eclipse
if [ -d "$PROD/Contents/Eclipse" ]; then PROD=$PROD/Contents/Eclipse; fi
B=$PROD/configuration/org.eclipse.equinox.simpleconfigurator/bundles.info
manifest() {
  if command -v unzip >/dev/null; then unzip -p "$J" META-INF/MANIFEST.MF
  else python3 -c 'import sys, zipfile; print(zipfile.ZipFile(sys.argv[1]).read("META-INF/MANIFEST.MF").decode())' "$J"; fi # Git Bash
}
V=$(manifest | tr -d '\r' | awk -F': ' '/^Bundle-Version/{print $2}')
N=$(manifest | tr -d '\r' | awk -F'[:;] *' '/^Bundle-SymbolicName/{print $2}')
mkdir -p "$PROD/plugins"
rm -f "$PROD/plugins/${N}_"*.jar
# "sed -i" differs between GNU and BSD, so filter through a temporary file
sed "/^$N,/d" "$B" > "$B.tmp"
mv "$B.tmp" "$B"
cp "$J" "$PROD/plugins/${N}_$V.jar"
echo "$N,$V,plugins/${N}_$V.jar,4,false" >> "$B"
echo "installed $N $V into $PROD"
