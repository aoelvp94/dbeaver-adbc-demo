package local.bench;

import org.jkiss.dbeaver.ext.adbc.model.*;
import org.jkiss.dbeaver.model.exec.*;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.*;
import java.time.OffsetDateTime;
import java.time.temporal.TemporalAccessor;
import java.util.*;

/**
 * Usage: Parity engine dataDir nativeDir [tablePrefix]. Compares the JDBC value (as DBeaver's JDBC handlers read it) with the
 * ADBC plugin value per column. Without a prefix it checks parity and wide_100k; with one (e.g. t_, from TypesSetup) it checks
 * every table whose name starts with it, plus paging windows on t_nulls. A table that fails is reported with its error.
 */
public class Parity {

    private static String jdbcUrl;

    public static void main(String[] args) throws Exception {
        Engines e = Engines.of(args[0], Path.of(args[1]), Path.of(args[2]));
        // Two DuckDB libraries cannot have the same file open on Windows, so JDBC reads a copy
        Path copy = Files.copy(Path.of(e.dbPath()), Path.of(args[1], "parity-jdbc." + e.name()), StandardCopyOption.REPLACE_EXISTING);
        jdbcUrl = "jdbc:" + e.name() + ":" + copy;
        AdbcDataSource ds = DBeaverHarness.open(e.harnessParams(), e.dbPath());
        StringBuilder out = new StringBuilder();
        out.append("{\"engine\":\"").append(e.name()).append("\",\"navigator\":").append(navigator(ds)).append(",\"tables\":[");
        boolean first = true;
        List<String> tables = args.length > 3 ? tables(ds, args[3]) : List.of("parity", "wide_100k");
        List<String[]> checks = new ArrayList<>();
        for (String table : tables) checks.add(new String[]{table, "0", "0"});
        if (tables.contains("t_nulls")) {
            // Grid-style paging: windows that start and end on either side of 1024/2048-row batch boundaries
            for (String[] w : List.of(new String[]{"2040", "20"}, new String[]{"1020", "8"}, new String[]{"4090", "200"}, new String[]{"0", "1"})) {
                checks.add(new String[]{"t_nulls", w[0], w[1]});
            }
        }
        for (String[] check : checks) {
            if (!first) out.append(',');
            first = false;
            try {
                out.append(compare(e, ds, check[0], Long.parseLong(check[1]), Long.parseLong(check[2])));
            } catch (Throwable t) {
                Throwable root = t;
                while (root.getCause() != null) root = root.getCause();
                out.append("{\"table\":").append(q(label(check[0], Long.parseLong(check[1]), Long.parseLong(check[2]))))
                    .append(",\"error\":").append(q(root.getClass().getSimpleName() + ": " + String.valueOf(root.getMessage()).lines().findFirst().orElse(""))).append('}');
            }
        }
        out.append("]}");
        ds.close();
        Files.delete(copy);
        System.out.println(out);
    }

    static String navigator(AdbcDataSource ds) throws Exception {
        List<String> items = new ArrayList<>();
        for (AdbcCatalog c : ds.getCatalogs(DBeaverHarness.MONITOR)) {
            for (AdbcSchema s : c.getSchemas(DBeaverHarness.MONITOR)) {
                for (AdbcTable t : s.getTables(DBeaverHarness.MONITOR)) {
                    List<String> cols = new ArrayList<>();
                    for (AdbcTableColumn col : t.getAttributes(DBeaverHarness.MONITOR)) {
                        cols.add(col.getName() + ":" + col.getTypeName());
                    }
                    items.add("\"" + c.getName() + "." + s.getName() + "." + t.getName() + " [" + t.getTableType() + "] " + String.join(", ", cols).replace("\"", "'") + "\"");
                }
            }
        }
        return "[" + String.join(",", items) + "]";
    }

    static List<String> tables(AdbcDataSource ds, String prefix) throws Exception {
        List<String> names = new ArrayList<>();
        for (AdbcCatalog c : ds.getCatalogs(DBeaverHarness.MONITOR)) {
            for (AdbcSchema s : c.getSchemas(DBeaverHarness.MONITOR)) {
                for (AdbcTable t : s.getTables(DBeaverHarness.MONITOR)) {
                    if (t.getName().startsWith(prefix)) names.add(t.getName());
                }
            }
        }
        Collections.sort(names);
        return names;
    }

    static String label(String table, long offset, long limit) {
        return limit > 0 ? table + " offset " + offset + " limit " + limit : table;
    }

    static String compare(Engines e, AdbcDataSource ds, String table, long offset, long limit) throws Exception {
        String sql = "SELECT * FROM " + table + " ORDER BY 1";
        String jdbcSql = limit > 0 ? sql + " LIMIT " + limit + " OFFSET " + offset : sql;
        List<Object[]> jdbcRows = new ArrayList<>();
        List<String> jdbcTypes = new ArrayList<>();
        List<String> names = new ArrayList<>();
        try (Connection c = DriverManager.getConnection(jdbcUrl); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(jdbcSql)) {
            ResultSetMetaData md = rs.getMetaData();
            JdbcFetch.Getter[] g = getters(md);
            for (int i = 1; i <= md.getColumnCount(); i++) {
                names.add(md.getColumnLabel(i));
                jdbcTypes.add(md.getColumnTypeName(i) + "/" + JDBCType.valueOf(md.getColumnType(i)).getName());
            }
            while (rs.next()) {
                Object[] row = new Object[g.length];
                for (int i = 0; i < g.length; i++) row[i] = g[i].get(rs, i + 1);
                jdbcRows.add(row);
            }
        }
        List<Object[]> adbcRows = new ArrayList<>();
        List<String> adbcTypes = new ArrayList<>();
        try (DBCSession session = ds.openSession(DBeaverHarness.MONITOR, DBCExecutionPurpose.USER, "")) {
            DBCStatement st = session.prepareStatement(DBCStatementType.QUERY, sql, false, false, false);
            if (limit > 0) st.setLimit(offset, limit);
            st.executeStatement();
            try (DBCResultSet rs = st.openResultSet()) {
                for (DBCAttributeMetaData a : rs.getMeta().getAttributes()) {
                    adbcTypes.add(((AdbcAttributeMeta) a).getArrowField().getType() + " -> " + a.getTypeName() + "/" + a.getDataKind());
                }
                int n = adbcTypes.size();
                while (rs.nextRow()) {
                    Object[] row = new Object[n];
                    for (int i = 0; i < n; i++) row[i] = rs.getAttributeValue(i);
                    adbcRows.add(row);
                }
            }
            st.close();
        }
        StringBuilder sb = new StringBuilder("{\"table\":\"" + label(table, offset, limit) + "\",\"jdbc_rows\":" + jdbcRows.size() + ",\"adbc_rows\":" + adbcRows.size() + ",\"columns\":[");
        for (int col = 0; col < names.size(); col++) {
            int mismatches = 0;
            String jClass = null, aClass = null, jSample = null, aSample = null, firstDiff = null;
            for (int r = 0; r < Math.min(jdbcRows.size(), adbcRows.size()); r++) {
                Object jv = jdbcRows.get(r)[col], av = adbcRows.get(r)[col];
                if (jClass == null && jv != null) { jClass = jv.getClass().getName(); jSample = display(jv); }
                if (aClass == null && av != null) { aClass = av.getClass().getName(); aSample = display(av); }
                if (!norm(jv).equals(norm(av))) {
                    if (mismatches == 0) firstDiff = "row " + r + ": jdbc=" + norm(jv) + " adbc=" + norm(av);
                    mismatches++;
                }
            }
            if (col > 0) sb.append(',');
            sb.append("{\"column\":").append(q(names.get(col)))
                .append(",\"jdbc_type\":").append(q(jdbcTypes.get(col)))
                .append(",\"adbc_type\":").append(q(adbcTypes.get(col)))
                .append(",\"jdbc_class\":").append(q(jClass)).append(",\"adbc_class\":").append(q(aClass))
                .append(",\"jdbc_sample\":").append(q(jSample)).append(",\"adbc_sample\":").append(q(aSample))
                .append(",\"mismatches\":").append(mismatches).append(",\"first_diff\":").append(q(firstDiff)).append('}');
        }
        return sb.append("]}").toString();
    }

    // JdbcFetch's getters, except that INTEGER uses getObject() (SQLite INTEGER is 64-bit, so getInt() truncates)
    // and a getter that throws (SQLite JDBC parsing DATE text) falls back to getString().
    static JdbcFetch.Getter[] getters(ResultSetMetaData md) throws SQLException {
        JdbcFetch.Getter[] g = JdbcFetch.getters(md);
        for (int i = 0; i < g.length; i++) {
            JdbcFetch.Getter typed = md.getColumnType(i + 1) == java.sql.Types.INTEGER ? ResultSet::getObject : g[i];
            g[i] = (rs, c) -> {
                try {
                    return typed.get(rs, c);
                } catch (SQLException | RuntimeException ex) {
                    try {
                        return rs.getString(c);
                    } catch (SQLException | RuntimeException again) {
                        return "JDBC error: " + again.getMessage(); // still report the ADBC value
                    }
                }
            };
        }
        return g;
    }

    static String display(Object v) {
        if (v instanceof byte[] b) return HexFormat.of().formatHex(b);
        return String.valueOf(v);
    }

    // Canonical form used to decide whether JDBC and ADBC agree on a value, ignoring the Java class used.
    static String norm(Object v) {
        if (v == null) return "null";
        if (v instanceof byte[] b) return "0x" + HexFormat.of().formatHex(b);
        if (v instanceof Timestamp t) return t.toLocalDateTime().toString();
        if (v instanceof java.sql.Date d) return d.toLocalDate().toString();
        if (v instanceof Time t) return t.toLocalTime().toString();
        if (v instanceof OffsetDateTime o) return o.toInstant().toString();
        if (v instanceof BigDecimal d) return d.stripTrailingZeros().toPlainString();
        if (v instanceof Boolean b) return b.toString();
        if (v instanceof Double d && !Double.isFinite(d)) return d.toString();
        if (v instanceof Float f && !Float.isFinite(f)) return Double.toString(f);
        // JDBC getDouble() widens FLOAT to double; compare the same widened value
        if (v instanceof Float f) return new BigDecimal(Double.toString(f.doubleValue())).stripTrailingZeros().toPlainString();
        if (v instanceof Number n) return new BigDecimal(n.toString()).stripTrailingZeros().toPlainString();
        if (v instanceof TemporalAccessor) return v.toString();
        return v.toString();
    }

    static String q(String s) {
        return s == null ? "null" : "\"" + s.replace("\\", "\\\\").replace("\"", "'") + "\"";
    }
}
