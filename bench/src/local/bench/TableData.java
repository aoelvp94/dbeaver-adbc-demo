package local.bench;

import org.jkiss.dbeaver.ext.adbc.model.*;
import org.jkiss.dbeaver.model.*;
import org.jkiss.dbeaver.model.data.*;
import org.jkiss.dbeaver.model.exec.*;
import org.jkiss.dbeaver.model.impl.AbstractExecutionSource;

import java.nio.file.Path;
import java.util.*;

import static local.bench.Concurrency.*;

/**
 * Usage: TableData duckdb|sqlite dataDir nativeDir, or TableData postgres|mysql|mssql|server driverLibrary
 * uri [schema [setup.sql]]. The user name and password can be in DBUSER and DBPASS. Reads every table and view
 * the way the Data tab does: pages, counts, sorting, and a filter on each column by one of its own values. Creates no
 * objects in the database, other than those of setup.sql. Exits with status 1 if any check fails.
 */
public class TableData {

    /** Columns whose values cannot be used in a filter: compared by the database in its own syntax or not at all. */
    static final Set<DBPDataKind> NO_FILTER = EnumSet.of(DBPDataKind.BINARY, DBPDataKind.ARRAY, DBPDataKind.STRUCT, DBPDataKind.OBJECT, DBPDataKind.UNKNOWN);
    /**
     * Values that do not work in a filter. Databases do not read intervals or infinite dates as Arrow prints them, TIMETZ
     * lost its offset and 24:00 is not a Java time. SQLite has no literal for infinity, and its driver cannot read a
     * column that changes type after the first rows. Trino compares a CHAR with a string only if the length is the same. PostgreSQL does not compare json and xml values,
     * nor MySQL json ones, and Redshift a SUPER with a string,
     * nor Snowflake its semi-structured types, nor BigQuery a GEOGRAPHY. The MySQL driver cannot read a TIME below 0 or above 24 hours.
     * SQL Server does not compare text, ntext and xml, nor a sql_variant with text of another type. Its driver cannot read a hierarchyid and
     * cuts the last of seven decimals of a second.
     */
    static final Set<String> KNOWN = Set.of("parity.iv", "t_interval.v", "t_date_infinity.v", "t_timestamp_infinity.v",
        "t_timetz.v", "t_time_24.v", "t_real_edges.v", "t_mixed_late", "types.iv", "types.j", "types.x",
        "types_all.j", "t_super.v", "time_long", "types_all.c_trino", "types_all.iv", "types_all.im",
        "t_hierarchyid", "types_all.ms_text", "types_all.ms_ntext", "types_all.ms_xml", "types_all.ms_variant", "types_all.ms_d7", "types_all.ms_o7",
        "types_all.s_variant", "types_all.s_array", "types_all.s_object", "types_all.s_geography");
    /** Databases of the server itself. */
    static final Set<String> SYSTEM = Set.of("mysql", "sys", "information_schema", "performance_schema", "system",
        "master", "msdb", "model", "tempdb", Edit.HOME);
    static int tables, filters;

    record Page(List<DBCAttributeMetaData> columns, List<Object[]> rows, String sql) {
    }

    public static void main(String[] args) throws Exception {
        AdbcDataSource ds;
        if (Set.of("postgres", "mysql", "mssql", "server").contains(args[0])) {
            ds = DBeaverHarness.open(DBeaverHarness.params(args[1], null, "uri"), args[2]);
        } else {
            Engines e = Engines.of(args[0], Path.of(args[1]), Path.of(args[2]));
            ds = DBeaverHarness.open(e.harnessParams(), e.dbPath(), true);
        }
        if (args.length > 4) { // for an embedded database that starts empty
            try (DBCSession session = session(ds, DBeaverHarness.MONITOR)) {
                for (String sql : java.nio.file.Files.readString(Path.of(args[4])).split(";\n")) {
                    if (!sql.isBlank()) execute(session, sql).close();
                }
            }
        }
        for (AdbcCatalog c : ds.getCatalogs(DBeaverHarness.MONITOR)) {
            if (!args[0].equals("postgres") && SYSTEM.contains(c.getName())) continue;
            for (AdbcSchema s : c.getSchemas(DBeaverHarness.MONITOR)) {
                if (s.getName().equals("information_schema") || s.getName().startsWith("pg_") || s.getName().equals(Edit.HOME)) continue;
                if (args.length > 3 && args[0].equals("server") && !s.getName().equals(args[3])) continue;
                for (AdbcTable t : s.getTables(DBeaverHarness.MONITOR)) {
                    if (KNOWN.contains(t.getName())) continue;
                    try {
                        table(ds, t);
                        tables++;
                    } catch (Throwable ex) {
                        report(t.getFullyQualifiedName(DBPEvaluationContext.DML), false, message(ex));
                    }
                }
            }
        }
        report("tables", tables > 0, tables + " read, " + filters + " columns filtered");
        ds.close();
        System.exit(failed ? 1 : 0);
    }

    static void table(AdbcDataSource ds, AdbcTable t) throws Exception {
        String name = t.getFullyQualifiedName(DBPEvaluationContext.DML);
        Page first = read(ds, t, null, 0, 200);
        long count = count(ds, t, null);
        same(name + " first page", Math.min(200, count), first.rows.size());
        if (count > 200) {
            // Tables without an order may return other rows, but never more or fewer
            same(name + " second page", Math.min(200, count - 200), read(ds, t, null, 200, 200).rows.size());
            same(name + " last page", Math.min(3, count), read(ds, t, null, count - 3, 200).rows.size());
        }
        if (count <= 200000) {
            same(name + " all rows", count, read(ds, t, null, 0, 0).rows.size());
        }
        List<AdbcTableColumn> columns = t.getAttributes(DBeaverHarness.MONITOR);
        same(name + " columns", first.columns.size(), columns.size());
        for (int i = 0; i < columns.size(); i++) {
            AdbcTableColumn column = columns.get(i);
            String where = name + "." + column.getName();
            DBCAttributeMetaData meta = first.columns.get(i);
            if (!column.getTypeName().equals(meta.getTypeName())) {
                report(where, false, "table says " + column.getTypeName() + ", result says " + meta.getTypeName());
            }
            int c = i;
            Object value = first.rows.stream().map(r -> r[c]).filter(Objects::nonNull).findFirst().orElse(null);
            if (value == null || NO_FILTER.contains(meta.getDataKind()) || KNOWN.contains(t.getName() + "." + column.getName())) continue;
            try {
                filter(ds, t, column, value, c);
                filters++;
            } catch (Exception ex) {
                report(where + " = " + value + " (" + value.getClass().getSimpleName() + ")", false, message(ex));
            }
        }
    }

    static void filter(AdbcDataSource ds, AdbcTable t, AdbcTableColumn column, Object value, int index) throws Exception {
        DBDAttributeConstraint c = new DBDAttributeConstraint(column, index);
        c.setOperator(DBCLogicalOperator.EQUALS);
        c.setValue(value);
        c.setPlainNameReference(true); // sort by name, as the grid does
        c.setOrderPosition(1);
        c.setOrderDescending(true);
        DBDDataFilter filter = new DBDDataFilter(List.of(c));
        long matching = count(ds, t, filter);
        Page page = read(ds, t, filter, 0, 200);
        if (matching < 1 || page.rows.size() != Math.min(200, matching)) {
            throw new IllegalStateException(matching + " counted, " + page.rows.size() + " read: " + page.sql.replace('\n', ' '));
        }
        for (Object[] row : page.rows) {
            if (!Objects.equals(row[index], value)) {
                throw new IllegalStateException("read " + row[index] + " instead");
            }
        }
    }

    static long count(AdbcDataSource ds, AdbcTable t, DBDDataFilter filter) throws Exception {
        try (DBCSession session = session(ds, DBeaverHarness.MONITOR)) {
            return t.countData(new AbstractExecutionSource(t, ds, t), session, filter, 0);
        }
    }

    static Page read(AdbcDataSource ds, AdbcTable t, DBDDataFilter filter, long offset, long limit) throws Exception {
        List<DBCAttributeMetaData> columns = new ArrayList<>();
        List<Object[]> rows = new ArrayList<>();
        try (DBCSession session = session(ds, DBeaverHarness.MONITOR)) {
            DBCStatistics statistics = t.readData(new AbstractExecutionSource(t, ds, t), session, new DBDDataReceiver() {
                @Override
                public void fetchStart(DBCSession s, DBCResultSet rs, long o, long m) throws DBCException {
                    columns.addAll(rs.getMeta().getAttributes());
                }

                @Override
                public void fetchRow(DBCSession s, DBCResultSet rs) throws DBCException {
                    Object[] row = new Object[columns.size()];
                    for (int i = 0; i < row.length; i++) row[i] = rs.getAttributeValue(i);
                    rows.add(row);
                }

                @Override
                public void fetchEnd(DBCSession s, DBCResultSet rs) {
                }

                @Override
                public void close() {
                }
            }, filter, offset, limit, 0, 0);
            return new Page(columns, rows, statistics.getQueryText());
        }
    }

    static void same(String what, long expected, long actual) {
        if (expected != actual) throw new IllegalStateException(what + ": expected " + expected + ", got " + actual);
    }
}
