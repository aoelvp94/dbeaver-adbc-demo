#!/usr/bin/env bash
set -euo pipefail
DEST="${1:-$(cd "$(dirname "$0")/.." && pwd)/plugin/org.jkiss.dbeaver.ext.adbc/lib}"
mkdir -p "$DEST"

artifacts=(
  "org.apache.arrow.adbc:adbc-core:0.25.0"
  "org.apache.arrow.adbc:adbc-driver-jni:0.25.0"
  "org.apache.arrow.adbc:adbc-driver-manager:0.25.0"
  "org.apache.arrow:arrow-c-data:19.0.0"
  "org.apache.arrow:arrow-format:19.0.0"
  "org.apache.arrow:arrow-memory-core:19.0.0"
  "org.apache.arrow:arrow-memory-unsafe:19.0.0"
  "org.apache.arrow:arrow-vector:19.0.0"
  "com.google.flatbuffers:flatbuffers-java:25.2.10"
  "com.fasterxml.jackson.core:jackson-annotations:2.21"
  "com.fasterxml.jackson.core:jackson-core:2.21.0"
  "com.fasterxml.jackson.core:jackson-databind:2.21.0"
  "com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.21.0"
  "commons-codec:commons-codec:1.21.0"
  "org.slf4j:slf4j-api:2.0.17"
)

if command -v mvn >/dev/null 2>&1; then
  for a in "${artifacts[@]}"; do
    mvn -q org.apache.maven.plugins:maven-dependency-plugin:3.7.0:copy \
      -Dartifact="$a" -DoutputDirectory="$DEST"
  done
else
  echo "maven not found; downloading jars from Maven Central with curl" >&2
  base="https://repo1.maven.org/maven2"
  for a in "${artifacts[@]}"; do
    IFS=: read -r g art ver <<<"$a"
    gpath=${g//./\/}
    curl -fsSL -o "$DEST/${art}-${ver}.jar" "$base/$gpath/$art/$ver/${art}-${ver}.jar"
  done
fi
echo "jars in $DEST"
ls -1 "$DEST"/*.jar
