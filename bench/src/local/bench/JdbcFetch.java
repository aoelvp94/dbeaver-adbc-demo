package local.bench;

import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Types;

/**
 * Per-column getters chosen by JDBC type, mirroring how DBeaver's JDBC value handlers read values.
 */
final class JdbcFetch {

    interface Getter {
        Object get(ResultSet rs, int col) throws SQLException;
    }

    static Getter[] getters(ResultSetMetaData md) throws SQLException {
        Getter[] g = new Getter[md.getColumnCount()];
        for (int i = 0; i < g.length; i++) {
            g[i] = switch (md.getColumnType(i + 1)) {
                case Types.BIGINT -> (rs, c) -> { long v = rs.getLong(c); return rs.wasNull() ? null : v; };
                case Types.INTEGER -> (rs, c) -> { int v = rs.getInt(c); return rs.wasNull() ? null : v; };
                case Types.SMALLINT, Types.TINYINT -> (rs, c) -> { short v = rs.getShort(c); return rs.wasNull() ? null : v; };
                case Types.DOUBLE, Types.FLOAT, Types.REAL -> (rs, c) -> { double v = rs.getDouble(c); return rs.wasNull() ? null : v; };
                case Types.DECIMAL, Types.NUMERIC -> ResultSet::getBigDecimal;
                case Types.VARCHAR, Types.CHAR, Types.LONGVARCHAR, Types.NVARCHAR -> ResultSet::getString;
                case Types.BOOLEAN, Types.BIT -> (rs, c) -> { boolean v = rs.getBoolean(c); return rs.wasNull() ? null : v; };
                case Types.DATE -> ResultSet::getDate;
                case Types.TIME -> ResultSet::getTime;
                case Types.TIMESTAMP -> ResultSet::getTimestamp;
                case Types.BINARY, Types.VARBINARY, Types.BLOB, Types.LONGVARBINARY -> ResultSet::getBytes;
                default -> ResultSet::getObject;
            };
        }
        return g;
    }

    private JdbcFetch() {
    }
}
