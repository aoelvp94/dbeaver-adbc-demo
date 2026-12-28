package local.bench;

import java.nio.file.Path;
import java.util.Map;

public record Engines(String name, String jdbcUrl, String adbcLib, String entrypoint, String dbOption, String dbPath) {

    /** The SQLite ADBC wheel uses the .so name on every system; DuckDB does not. */
    static final String DUCKDB_LIB = System.getProperty("os.name").startsWith("Windows") ? "duckdb.dll"
        : System.getProperty("os.name").startsWith("Mac") ? "libduckdb.dylib" : "libduckdb.so";

    public static Engines of(String engine, Path dataDir, Path nativeDir) {
        return switch (engine) {
            case "duckdb" -> new Engines("duckdb", "jdbc:duckdb:" + dataDir.resolve("bench.duckdb"),
                nativeDir.resolve(DUCKDB_LIB).toString(), "duckdb_adbc_init", "path", dataDir.resolve("bench.duckdb").toString());
            case "sqlite" -> new Engines("sqlite", "jdbc:sqlite:" + dataDir.resolve("bench.sqlite"),
                nativeDir.resolve("libadbc_driver_sqlite.so").toString(), null, "uri", dataDir.resolve("bench.sqlite").toString());
            default -> throw new IllegalArgumentException(engine);
        };
    }

    public Map<String, String> adbcOptions() {
        return Map.of(dbOption, dbPath);
    }

    public Map<String, String> harnessParams() {
        return DBeaverHarness.params(adbcLib, entrypoint, dbOption);
    }
}
