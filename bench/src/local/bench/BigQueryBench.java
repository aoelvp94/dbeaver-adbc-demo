package local.bench;

import org.jkiss.dbeaver.ext.adbc.model.AdbcDataSource;

import java.io.File;
import java.net.*;
import java.sql.*;
import java.util.Properties;

/**
 * JDBC and the ADBC plugin on BigQuery, interleaved in one JVM. A different comment in each query keeps it out of the query cache.
 * Usage: BigQueryBench driverLibrary adbcUri project jdbcJar jdbcOptions setup | table rounds | table compare
 * Both sign in with the computer's Google login. jdbcOptions can be "" or, for example, "EnableHighThroughputAPI=1".
 * {@code setup} replaces adbc_types.wide_1m. Run {@code compare} with -Duser.timezone=UTC.
 */
public class BigQueryBench {
    public static void main(String[] a) throws Exception {
        AdbcDataSource ds = DBeaverHarness.open(DBeaverHarness.params(a[0], null, "uri"), a[1]);
        if (a[5].equals("setup")) {
            SnowflakeBench.run(ds, "CREATE OR REPLACE TABLE adbc_types.wide_1m AS SELECT i AS id, MOD(i, 100000) AS i32, i / 3 AS dbl, NUMERIC '1.2345' * i AS `dec`, CONCAT('name_', i) AS s, TO_HEX(MD5(CAST(i AS STRING))) AS s2, "
                + "DATETIME_ADD(DATETIME '2020-01-01 00:00:00', INTERVAL i * 1000003 MICROSECOND) AS ts, TIMESTAMP_ADD(TIMESTAMP '2020-01-01 00:00:00+00', INTERVAL i SECOND) AS tstz, "
                + "DATE_ADD(DATE '2000-01-01', INTERVAL MOD(i, 10000) DAY) AS dt, MOD(i, 2) = 0 AS flag, IF(MOD(i, 10) = 0, NULL, i) AS nullable_id FROM UNNEST(GENERATE_ARRAY(0, 999999)) AS i");
            System.out.println("ok");
            System.exit(0);
        }
        // on its own, because the jar has its own copy of Arrow
        ClassLoader loader = new URLClassLoader(new URL[]{new File(a[3]).toURI().toURL()}, ClassLoader.getPlatformClassLoader());
        Thread.currentThread().setContextClassLoader(loader);
        Driver driver = (Driver) loader.loadClass("com.google.cloud.bigquery.jdbc.BigQueryDriver").getConstructor().newInstance();
        Connection jdbc = driver.connect("jdbc:bigquery://https://www.googleapis.com/bigquery/v2:443;ProjectId=" + a[2] + ";OAuthType=3;" + a[4], new Properties());
        long run = System.currentTimeMillis();
        int[] n = {0};
        SnowflakeBench.compare(ds, jdbc, a[5], () -> "SELECT /* " + run + " " + n[0]++ + " */ * FROM " + a[5], a[6]);
        System.exit(0);
    }
}
