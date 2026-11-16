# Plugin jars (not committed)

`scripts/fetch-plugin-libs.sh` downloads these from Maven Central into this directory. The OSGi bundle classpath in `META-INF/MANIFEST.MF` expects these exact file names:

- `adbc-core-0.25.0.jar` (`org.apache.arrow.adbc:adbc-core:0.25.0`)
- `adbc-driver-jni-0.25.0.jar` (`org.apache.arrow.adbc:adbc-driver-jni:0.25.0`)
- `adbc-driver-manager-0.25.0.jar` (`org.apache.arrow.adbc:adbc-driver-manager:0.25.0`)
- `arrow-c-data-19.0.0.jar` (`org.apache.arrow:arrow-c-data:19.0.0`)
- `arrow-format-19.0.0.jar` (`org.apache.arrow:arrow-format:19.0.0`)
- `arrow-memory-core-19.0.0.jar` (`org.apache.arrow:arrow-memory-core:19.0.0`)
- `arrow-memory-unsafe-19.0.0.jar` (`org.apache.arrow:arrow-memory-unsafe:19.0.0`)
- `arrow-vector-19.0.0.jar` (`org.apache.arrow:arrow-vector:19.0.0`)
- `flatbuffers-java-25.2.10.jar` (`com.google.flatbuffers:flatbuffers-java:25.2.10`)
- `jackson-annotations-2.21.jar` (`com.fasterxml.jackson.core:jackson-annotations:2.21`)
- `jackson-core-2.21.0.jar` (`com.fasterxml.jackson.core:jackson-core:2.21.0`)
- `jackson-databind-2.21.0.jar` (`com.fasterxml.jackson.core:jackson-databind:2.21.0`)
- `jackson-datatype-jsr310-2.21.0.jar` (`com.fasterxml.jackson.datatype:jackson-datatype-jsr310:2.21.0`)
- `commons-codec-1.21.0.jar` (`commons-codec:commons-codec:1.21.0`)
- `slf4j-api-2.0.17.jar` (`org.slf4j:slf4j-api:2.0.17`)
