#!/usr/bin/env bash
# Compile the benchmark harness and write cp-final.txt.
# Usage: build.sh <dbeaver-plugins-dir>
#   <dbeaver-plugins-dir>: the plugins/ folder of a DBeaver CE build that has the ADBC plugin installed,
#   e.g. .../DBeaver.app/Contents/Eclipse/plugins (macOS) or .../dbeaver/plugins (Linux).
# Needs JDK 21 (JAVA_HOME) and Maven (mvn on PATH or MVN=...).
set -euo pipefail
cd "$(dirname "$0")"
PLUGINS=${1:?DBeaver plugins directory}
MVN=${MVN:-mvn}
JAVA_BIN="${JAVA_HOME:+$JAVA_HOME/bin/}"

# Arrow / ADBC / JDBC drivers from bench/pom.xml
"$MVN" -q -B -f pom.xml dependency:build-classpath -Dmdep.outputFile=cp.txt

# DBeaver model classes the plugin and harness link against, plus the plugin itself
dbeaver_cp=""
for b in org.jkiss.dbeaver.ext.adbc org.jkiss.dbeaver.model org.jkiss.dbeaver.data.transfer org.jkiss.utils \
         org.eclipse.equinox.common org.eclipse.equinox.app org.eclipse.core.runtime org.eclipse.osgi com.google.gson; do
  jar=$(ls "$PLUGINS"/${b}_*.jar 2>/dev/null | sort | tail -n1)
  [ -n "$jar" ] || { echo "missing ${b}_*.jar in $PLUGINS" >&2; exit 1; }
  dbeaver_cp="$dbeaver_cp:$jar"
done
echo "$(cat cp.txt)$dbeaver_cp" > cp-final.txt

rm -rf out
mkdir -p out
"${JAVA_BIN}javac" --release 21 -d out -cp "$(cat cp-final.txt)" src/local/bench/*.java
echo "compiled harness into bench/out; classpath in bench/cp-final.txt"
