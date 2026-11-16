package local.bench;

import org.jkiss.dbeaver.ext.adbc.model.*;
import org.jkiss.dbeaver.model.exec.*;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.sql.*;
import java.time.OffsetDateTime;
import java.time.temporal.TemporalAccessor;
import java.util.*;

/**
 * Usage: Parity engine dataDir nativeDir. Compares the JDBC value (as DBeaver's JDBC handlers read it) with the ADBC plugin value per column.
 */
public class Parity {

    public static void main(String[] args) throws Exception {
        Engines e = Engines.of(args[0], Path.of(args[1]), Path.of(args[2]));
        AdbcDataSource ds = DBeaverHarness.open(e.harnessParams(), e.dbPath());
        StringBuilder out = new StringBuilder();
        out.append("{\"engine\":\"").append(e.name()).append("\",\"navigator\":").append(navigator(ds)).append(",\"tables\":[");
        boolean first = true;
        for (String table : List.of("parity", "wide_100k")) {
            if (!first) out.append(',');
            first = false;
            out.append(compare(e, ds, table));
        }
        out.append("]}");
        ds.close();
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

    static String compare(Engines e, AdbcDataSource ds, String table) throws Exception {
        String sql = "SELECT * FROM " + table + " ORDER BY 1";
        List<Object[]> jdbcRows = new ArrayList<>();
        List<String> jdbcTypes = new ArrayList<>();
        List<String> names = new ArrayList<>();
        try (Connection c = DriverManager.getConnection(e.jdbcUrl()); Statement st = c.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            ResultSetMetaData md = rs.getMetaData();
            JdbcFetch.Getter[] g = JdbcFetch.getters(md);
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
        StringBuilder sb = new StringBuilder("{\"table\":\"" + table + "\",\"jdbc_rows\":" + jdbcRows.size() + ",\"adbc_rows\":" + adbcRows.size() + ",\"columns\":[");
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
        if (v instanceof Float f) return new BigDecimal(f.toString()).stripTrailingZeros().toPlainString();
        if (v instanceof Number n) return new BigDecimal(n.toString()).stripTrailingZeros().toPlainString();
        if (v instanceof TemporalAccessor) return v.toString();
        return v.toString();
    }

    static String q(String s) {
        return s == null ? "null" : "\"" + s.replace("\\", "\\\\").replace("\"", "'") + "\"";
    }
}
