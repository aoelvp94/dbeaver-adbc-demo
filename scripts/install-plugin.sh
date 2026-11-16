#!/usr/bin/env bash
# Copy the built ADBC plugin jar into a DBeaver CE product and register it in bundles.info.
# Usage: install-plugin.sh <plugin-jar> <dbeaver-ce-product-dir>
set -euo pipefail
J=${1:?plugin jar}
PROD=${2:?DBeaver CE product directory}
B=$PROD/configuration/org.eclipse.equinox.simpleconfigurator/bundles.info
V=$(unzip -p "$J" META-INF/MANIFEST.MF | tr -d '\r' | awk -F': ' '/^Bundle-Version/{print $2}')
mkdir -p "$PROD/plugins"
rm -f "$PROD"/plugins/org.jkiss.dbeaver.ext.adbc_*.jar
sed -i '/^org.jkiss.dbeaver.ext.adbc,/d' "$B"
cp "$J" "$PROD/plugins/org.jkiss.dbeaver.ext.adbc_$V.jar"
echo "org.jkiss.dbeaver.ext.adbc,$V,plugins/org.jkiss.dbeaver.ext.adbc_$V.jar,4,false" >> "$B"
echo "installed $V into $PROD"
