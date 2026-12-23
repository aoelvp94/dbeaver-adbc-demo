#!/usr/bin/env bash
# Copy the built ADBC plugin jar into a DBeaver CE product and register it in bundles.info.
# Usage: install-plugin.sh <plugin-jar> <dbeaver-ce-product-dir | DBeaver.app>
set -euo pipefail
J=${1:?plugin jar}
PROD=${2:?DBeaver CE product directory}
# macOS bundles keep the Eclipse product under Contents/Eclipse
if [ -d "$PROD/Contents/Eclipse" ]; then PROD=$PROD/Contents/Eclipse; fi
B=$PROD/configuration/org.eclipse.equinox.simpleconfigurator/bundles.info
V=$(unzip -p "$J" META-INF/MANIFEST.MF | tr -d '\r' | awk -F': ' '/^Bundle-Version/{print $2}')
mkdir -p "$PROD/plugins"
rm -f "$PROD"/plugins/org.jkiss.dbeaver.ext.adbc_*.jar
# "sed -i" differs between GNU and BSD, so filter through a temporary file
sed '/^org.jkiss.dbeaver.ext.adbc,/d' "$B" > "$B.tmp"
mv "$B.tmp" "$B"
cp "$J" "$PROD/plugins/org.jkiss.dbeaver.ext.adbc_$V.jar"
echo "org.jkiss.dbeaver.ext.adbc,$V,plugins/org.jkiss.dbeaver.ext.adbc_$V.jar,4,false" >> "$B"
echo "installed $V into $PROD"
