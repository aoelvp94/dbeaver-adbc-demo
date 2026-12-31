package local.bench;

import org.jkiss.dbeaver.ext.adbc.model.*;
import org.jkiss.dbeaver.model.*;
import org.jkiss.dbeaver.model.data.*;
import org.jkiss.dbeaver.model.exec.*;
import org.jkiss.dbeaver.model.impl.AbstractExecutionSource;
import org.jkiss.dbeaver.model.struct.*;

import java.nio.file.Path;
import java.util.*;

import static local.bench.Concurrency.*;

/**
 * Usage: Edit duckdb|sqlite dataDir nativeDir, or Edit postgres|mysql|mssql driverLibrary uri [setup.sql]. The user name and
 * password can be in DBUSER and DBPASS. Changes rows the way the Data tab and an import do. Creates tables named edit_* and
 * copy_* and drops them at the end, on a server in a schema or database named adbc_edit. MySQL and SQL Server need the tables of mysql.sql and mssql.sql. Exits with status 1 if any check fails.
 */
public class Edit {

    /**
     * DuckDB returns BIT and BIGNUM as bytes, and the largest UHUGEINT as -1. It refuses all three, as it does infinite dates.
     * 24:00 is not a Java time. SQLite's driver cannot read the last two, nor MySQL's a TIME below 0.
     */
    static final Set<String> KNOWN = Set.of("t_bit", "t_bignum", "t_uhugeint", "t_date_infinity", "t_timestamp_infinity", "t_time_24",
        "t_real_edges", "t_mixed_late", "time_long", "t_hierarchyid");
    static final int ROWS = 3000;
    /** The schema or database for this check on a server, so that it leaves the test tables as they are. */
    static final String HOME = "adbc_edit";
    static final String[] TEXTS = {"it's", "back\\slash", "end\\", "line\\\nend\\\r\n", "\"quoted\"", "line\nbreak\ttab", "a ? b :c $1", "ñandú 🦆", "'; DROP TABLE edit_a; --",
        "') , ('x", "", " spaces ", "NULL", "1e5", "true", "-- x", "%_"};

    record Location(String catalog, String schema) {
    }

    public static void main(String[] args) throws Exception {
        boolean server = !Set.of("duckdb", "sqlite").contains(args[0]);
        AdbcDataSource ds = open(args, server);
        if (server && args.length > 3) {
            for (String sql : java.nio.file.Files.readString(Path.of(args[3])).replace("adbc_types", HOME).split(";\n")) {
                if (!sql.isBlank()) run(ds, sql);
            }
        }
        boolean databases = args[0].equals("mysql") || args[0].equals("mssql");
        if (databases) {
            run(ds, "DROP DATABASE IF EXISTS " + HOME);
            run(ds, "CREATE DATABASE " + HOME);
        }
        String source = databases ? "adbc_types" : HOME;
        Location home = null;
        List<AdbcTable> originals = new ArrayList<>();
        for (AdbcCatalog c : ds.getCatalogs(DBeaverHarness.MONITOR)) {
            if (databases && TableData.SYSTEM.contains(c.getName())) continue;
            for (AdbcSchema s : c.getSchemas(DBeaverHarness.MONITOR)) {
                if (args[0].equals("mssql") && !s.getName().equals("dbo")) continue;
                if (s.getName().equals("information_schema") || s.getName().startsWith("pg_") || server && !(source.equals(s.getName()) || source.equals(c.getName()))) continue;
                for (AdbcTable t : s.getTables(DBeaverHarness.MONITOR)) {
                    home = new Location(databases ? HOME : c.getName(), s.getName());
                    if (t.getEntityType() == DBSEntityType.TABLE && !t.getName().startsWith("sqlite_") && !KNOWN.contains(t.getName())) originals.add(t);
                    if (t.getEntityType() == DBSEntityType.VIEW) {
                        report("view " + t.getName() + " can only be read", !Arrays.asList(t.getSupportedFeatures()).contains(DBSDataManipulator.FEATURE_DATA_UPDATE), "");
                    }
                }
            }
        }
        String prefix = (home.catalog.isEmpty() ? "" : q(ds, home.catalog) + ".") + (home.schema.isEmpty() ? "" : q(ds, home.schema) + ".");
        List<String> created = new ArrayList<>(List.of("edit_a", "edit_b", "edit_c"));
        created.forEach(name -> quiet(ds, "DROP TABLE IF EXISTS " + prefix + name));
        String text = args[0].equals("mssql") ? "NVARCHAR(100)" : "VARCHAR(100)"; // its VARCHAR has only the characters of a code page
        run(ds, "CREATE TABLE " + prefix + "edit_a (id INTEGER NOT NULL PRIMARY KEY, name " + text + ", n INTEGER DEFAULT 7, d DATE)");
        run(ds, "CREATE TABLE " + prefix + "edit_b (a INTEGER NOT NULL, x INTEGER, " + q(ds, "b 'c") + " INTEGER NOT NULL, PRIMARY KEY (a, " + q(ds, "b 'c") + "))");
        run(ds, "CREATE TABLE " + prefix + "edit_c (id INTEGER, name " + text + ")");
        int number = 0;
        Map<String, AdbcTable> copies = new LinkedHashMap<>();
        for (AdbcTable t : originals) {
            String name = "copy_" + number++;
            quiet(ds, "DROP TABLE IF EXISTS " + prefix + name);
            String from = t.getFullyQualifiedName(DBPEvaluationContext.DML);
            if (args[0].equals("mssql")) {
                run(ds, "SELECT TOP 0 t.* INTO " + prefix + name + " FROM (SELECT 1 AS one) o LEFT JOIN " + from + " t ON 1 = 0"); // all columns take NULL
            } else run(ds, "CREATE TABLE " + prefix + name + (server ? args[0].equals("mysql") ? " LIKE " + from : " (LIKE " + from + ")" : " AS SELECT * FROM " + from + " LIMIT 0"));
            created.add(name);
            copies.put(name, t);
        }
        ds.close();
        AdbcDataSource again = open(args, server); // knows the new tables
        AdbcSchema schema = again.getCatalogs(DBeaverHarness.MONITOR).stream().flatMap(c -> {
            try {
                return c.getSchemas(DBeaverHarness.MONITOR).stream();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }).filter(s -> has(s, "edit_a")).findFirst().orElseThrow();
        try {
            changes(again, table(schema, "edit_a"), table(schema, "edit_b"), table(schema, "edit_c"));
            for (Map.Entry<String, AdbcTable> copy : copies.entrySet()) {
                try {
                    copy(again, reopen(again, copy.getValue()), table(schema, copy.getKey()));
                } catch (Throwable e) {
                    report("copy of " + copy.getValue().getName(), false, message(e));
                }
            }
        } finally {
            created.forEach(name -> quiet(again, "DROP TABLE IF EXISTS " + prefix + name));
            if (server) quiet(again, databases ? "DROP DATABASE " + HOME : "DROP SCHEMA " + HOME + " CASCADE");
            again.close();
        }
        System.exit(failed ? 1 : 0);
    }

    static void changes(AdbcDataSource ds, AdbcTable a, AdbcTable b, AdbcTable c) throws Exception {
        report("primary key", key(a).equals(List.of("id")) && key(b).equals(List.of("a", "b 'c")) && key(c).isEmpty(), key(a) + " " + key(b) + " " + key(c));
        report("table editor saves", !ds.getInfo().isReadOnlyMetaData(), "");
        long inserted = change(ds, a, "insert", new String[]{"id", "name", "n", "d"}, 0, new Object[][]{{1, "one", null, null}});
        String first = show(ds, a);
        report("one row, with a default", inserted == 1 && first.equals("[1, one, 7, null]"), inserted + " " + first);
        Object[][] rows = new Object[TEXTS.length][];
        for (int i = 0; i < rows.length; i++) rows[i] = new Object[]{i + 10, TEXTS[i], i % 3 == 0 ? null : i, "2024-02-29"};
        inserted = change(ds, a, "insert", new String[]{"id", "name", "n", "d"}, 0, rows);
        List<Object[]> read = read(ds, a);
        boolean same = read.size() == rows.length + 1;
        for (int i = 0; same && i < rows.length; i++) {
            Object[] row = read.get(i + 1);
            same = TEXTS[i].equals(row[1]) && String.valueOf(row[2]).equals(i % 3 == 0 ? "7" : "" + i) && String.valueOf(row[3]).startsWith("2024-02-29");
        }
        report("rows with special text", same && inserted == rows.length, inserted + " " + show(ds, a));
        long updated = 0;
        for (int i = 0; i < TEXTS.length; i++) updated += change(ds, a, "update", new String[]{"name", "n", "id"}, 2, new Object[][]{{TEXTS[TEXTS.length - 1 - i], "" + -i, i + 10}});
        read = read(ds, a);
        same = "one".equals(read.get(0)[1]);
        for (int i = 0; i < TEXTS.length; i++) same &= TEXTS[TEXTS.length - 1 - i].equals(read.get(i + 1)[1]) && ("" + -i).equals("" + read.get(i + 1)[2]);
        report("update by primary key", same && updated == TEXTS.length, updated + " " + show(ds, a));
        updated = change(ds, a, "update", new String[]{"name", "id"}, 1, new Object[][]{{null, 10}}) + change(ds, a, "update", new String[]{"name", "id"}, 1, new Object[][]{{"x", 9999}});
        report("update to NULL, and of no row", updated == 1 && read(ds, a).get(1)[1] == null, updated + " " + show(ds, a));
        // Text of a file must stay a value, also in a column that is not text
        for (String text : List.of("'2024-01-01'), (98, 'x', 1, '2024-01-01'", "'2024-01-01'; DELETE FROM edit_a; --'", "0 OR 1=1", "1); DELETE FROM edit_a; --")) {
            for (String column : List.of("n", "d")) {
                try {
                    change(ds, a, "insert", new String[]{"id", column}, 0, new Object[][]{{99, text}});
                } catch (Exception expected) {
                    // not a number or date
                }
                try {
                    change(ds, a, "delete", new String[]{"id", column}, 0, new Object[][]{{99, text}});
                } catch (Exception expected) {
                }
                run(ds, "DELETE FROM " + a.getFullyQualifiedName(DBPEvaluationContext.DML) + " WHERE id = 99");
            }
        }
        report("text stays a value", read(ds, a).size() == rows.length + 1, show(ds, a));
        long deleted = change(ds, a, "delete", new String[]{"id"}, 0, new Object[][]{{10}, {12}});
        report("delete", deleted == 2 && read(ds, a).size() == rows.length - 1, deleted + " " + show(ds, a));
        change(ds, b, "insert", new String[]{"a", "x", "b 'c"}, 0, new Object[][]{{1, 1, 1}, {1, 1, 2}, {2, 1, 1}});
        updated = change(ds, b, "update", new String[]{"x", "a", "b 'c"}, 1, new Object[][]{{5, 1, 2}});
        report("key of two columns", updated == 1 && show(ds, b).equals("[1, 1, 1][1, 5, 2][2, 1, 1]"), updated + " " + show(ds, b));
        change(ds, c, "insert", new String[]{"id", "name"}, 0, new Object[][]{{1, null}, {2, "x"}, {null, null}});
        deleted = change(ds, c, "delete", new String[]{"id", "name"}, 0, new Object[][]{{1, null}});
        report("a row without a key", deleted == 1 && read(ds, c).size() == 2, deleted + " " + show(ds, c));
        try (DBCSession session = session(ds, DBeaverHarness.MONITOR)) {
            c.truncateData(session, new AbstractExecutionSource(c, ds, c));
        }
        report("truncate", read(ds, c).isEmpty(), show(ds, c));
        try {
            change(ds, a, "insert", new String[]{"id"}, 0, new Object[][]{{11}});
            report("error of the database", false, "no error for a repeated key");
        } catch (Exception e) {
            report("error of the database", true, "");
        }
        // Other work while a result is open
        try (DBCSession session = session(ds, DBeaverHarness.MONITOR); DBCStatement s = execute(session, "SELECT * FROM " + a.getFullyQualifiedName(DBPEvaluationContext.DML));
             DBCResultSet rs = s.openResultSet()) {
            int count = rs.nextRow() ? 1 : 0;
            change(ds, a, "update", new String[]{"n", "id"}, 1, new Object[][]{{1000, 11}});
            while (rs.nextRow()) count++;
            report("change with an open result", count == rows.length - 1, count + " rows");
        }
    }

    /** Writes the rows of a table into its empty copy, and each value again as text, and compares what comes back. */
    static void copy(AdbcDataSource ds, AdbcTable from, AdbcTable to) throws Exception {
        TableData.Page page = TableData.read(ds, from, null, 0, ROWS);
        List<AdbcTableColumn> all = to.getAttributes(DBeaverHarness.MONITOR);
        List<Integer> usable = new ArrayList<>();
        for (int i = 0; i < all.size(); i++) if (!all.get(i).getDataKind().isComplex()) usable.add(i);
        if (usable.isEmpty() || page.rows().isEmpty()) return;
        DBSAttributeBase[] columns = usable.stream().map(all::get).toArray(DBSAttributeBase[]::new);
        String name = "copy of " + from.getName();
        for (boolean text : new boolean[]{false, true}) {
            List<String> bad = new ArrayList<>();
            for (int c = 0; c < columns.length; c++) { // one by one, to find the columns that fail
                int index = usable.get(c);
                if (columns[c].getName().equals("ms_rowversion")) continue; // the database writes it
                if (text && columns[c].getDataKind() == DBPDataKind.BINARY) continue; // shown shortened, and not edited as text
                run(ds, "DELETE FROM " + to.getFullyQualifiedName(DBPEvaluationContext.DML));
                List<Object> expected = new ArrayList<>();
                boolean needsId = c > 0 && all.get(0).isRequired();
                DBSAttributeBase[] written = needsId ? new DBSAttributeBase[]{columns[0], columns[c]} : new DBSAttributeBase[]{columns[c]};
                try (DBCSession session = session(ds, DBeaverHarness.MONITOR);
                     DBSDataManipulator.ExecuteBatch batch = to.insertData(session, written, null, new AbstractExecutionSource(to, ds, to), Map.of())) {
                    DBDValueHandler handler = DBUtils.findValueHandler(session, columns[c]);
                    int id = 0;
                    for (Object[] row : page.rows()) {
                        if (row[index] == null || text && row[index] instanceof byte[]) continue;
                        Object value = handler.getValueFromObject(session, columns[c], row[index], false, false);
                        if (text) value = handler.getValueFromObject(session, columns[c], handler.getValueDisplayString(columns[c], value, DBDDisplayFormat.EDIT), false, false);
                        batch.add(needsId ? new Object[]{id++, value} : new Object[]{value});
                        expected.add(row[index]);
                    }
                    if (expected.isEmpty()) continue;
                    batch.execute(session, Map.of());
                    List<Object> actual = new ArrayList<>(TableData.read(ds, to, null, 0, 0).rows().stream().map(r -> r[index]).toList());
                    if (!sorted(expected).equals(sorted(actual))) {
                        int i = 0;
                        List<String> x = sorted(expected), y = sorted(actual);
                        while (i < x.size() && i < y.size() && x.get(i).equals(y.get(i))) i++;
                        bad.add(all.get(index).getName() + " " + all.get(index).getTypeName() + ": " + (i < x.size() ? x.get(i) : "-") + " became " + (i < y.size() ? y.get(i) : "-"));
                    }
                } catch (Exception e) {
                    bad.add(all.get(index).getName() + " " + all.get(index).getTypeName() + ": " + message(e).lines().findFirst().orElse(""));
                }
            }
            report(name + (text ? " as text" : ""), bad.isEmpty(), String.join("\n    ", bad));
        }
    }

    static List<String> sorted(List<Object> values) {
        return values.stream().map(v -> v instanceof byte[] bytes ? HexFormat.of().formatHex(bytes) : String.valueOf(v)).sorted().toList();
    }

    static long change(AdbcDataSource ds, AdbcTable t, String kind, String[] names, int keys, Object[][] rows) throws Exception {
        DBSAttributeBase[] columns = new DBSAttributeBase[names.length];
        for (int i = 0; i < names.length; i++) columns[i] = Objects.requireNonNull(t.getAttribute(DBeaverHarness.MONITOR, names[i]));
        AbstractExecutionSource source = new AbstractExecutionSource(t, ds, t);
        t.getConstraints(DBeaverHarness.MONITOR);
        try (DBCSession session = session(ds, DBeaverHarness.MONITOR); DBSDataManipulator.ExecuteBatch batch = switch (kind) {
            case "insert" -> t.insertData(session, columns, null, source, Map.of());
            case "update" -> t.updateData(session, Arrays.copyOf(columns, keys), Arrays.copyOfRange(columns, keys, columns.length), null, source);
            default -> t.deleteData(session, columns, source);
        }) {
            for (Object[] row : rows) batch.add(row);
            return Math.max(0, batch.execute(session, Map.of()).getRowsUpdated()); // DBeaver 26.0 gives -1 for no rows
        }
    }

    static List<String> key(AdbcTable t) throws Exception {
        List<String> names = new ArrayList<>();
        for (DBSEntityConstraint constraint : t.getConstraints(DBeaverHarness.MONITOR)) {
            for (DBSEntityAttributeRef ref : ((DBSEntityReferrer) constraint).getAttributeReferences(DBeaverHarness.MONITOR)) names.add(ref.getAttribute().getName());
            if (!DBUtils.isIdentifierConstraint(DBeaverHarness.MONITOR, constraint)) names.add("not an identifier");
        }
        return names;
    }

    static List<Object[]> read(AdbcDataSource ds, AdbcTable t) throws Exception {
        List<Object[]> rows = new ArrayList<>(TableData.read(ds, t, null, 0, 0).rows());
        rows.sort(Comparator.comparing((Object[] r) -> r[0] == null ? Long.MAX_VALUE : ((Number) r[0]).longValue()).thenComparing(r -> String.valueOf(r[r.length - 1])));
        return rows;
    }

    static String show(AdbcDataSource ds, AdbcTable t) throws Exception {
        StringBuilder text = new StringBuilder();
        for (Object[] row : read(ds, t)) text.append(Arrays.toString(row));
        return text.toString();
    }

    static AdbcDataSource open(String[] args, boolean server) throws Exception {
        if (server) return DBeaverHarness.open(DBeaverHarness.params(args[1], null, "uri"), args[2]);
        Engines e = Engines.of(args[0], Path.of(args[1]), Path.of(args[2]));
        return DBeaverHarness.open(e.harnessParams(), e.dbPath(), true);
    }

    static boolean has(AdbcSchema schema, String name) {
        try {
            return schema.getTables(DBeaverHarness.MONITOR).stream().anyMatch(t -> t.getName().equals(name));
        } catch (Exception e) {
            return false;
        }
    }

    static AdbcTable table(AdbcSchema schema, String name) throws Exception {
        return schema.getTables(DBeaverHarness.MONITOR).stream().filter(t -> t.getName().equals(name)).findFirst().orElseThrow();
    }

    /** The same table in another connection. How to read it depends on the database, which a closed one no longer knows. */
    static AdbcTable reopen(AdbcDataSource ds, AdbcTable t) throws Exception {
        for (AdbcCatalog c : ds.getCatalogs(DBeaverHarness.MONITOR)) {
            for (AdbcSchema s : c.getSchemas(DBeaverHarness.MONITOR)) {
                if (c.getName().equals(t.getParentObject().getParentObject().getName()) && s.getName().equals(t.getParentObject().getName())) return table(s, t.getName());
            }
        }
        throw new IllegalStateException(t.getName() + " is gone");
    }

    static String q(AdbcDataSource ds, String name) {
        return DBUtils.getQuotedIdentifier(ds, name);
    }

    static void run(AdbcDataSource ds, String sql) throws Exception {
        try (DBCSession session = session(ds, DBeaverHarness.MONITOR)) {
            execute(session, sql).close();
        }
    }

    static void quiet(AdbcDataSource ds, String sql) {
        try {
            run(ds, sql);
        } catch (Exception e) {
            // not there
        }
    }
}
