package local.bench;

import org.jkiss.dbeaver.ext.adbc.model.AdbcDataSource;

/** Usage: Sql driverLibrary uri statement... Runs each statement and prints its first value. The login can be in DBUSER and DBPASS. */
public class Sql {
    public static void main(String[] args) throws Exception {
        AdbcDataSource ds = DBeaverHarness.open(DBeaverHarness.params(args[0], null, "uri"), args[1]);
        for (int i = 2; i < args.length; i++) {
            System.out.println(args[i] + " -> " + Servers.one(ds, args[i]));
        }
        System.exit(0);
    }
}
