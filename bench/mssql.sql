-- sqlcmd, UTF-8. Creates two databases of its own.
SET QUOTED_IDENTIFIER ON;
GO
IF DB_ID('adbc_types') IS NOT NULL DROP DATABASE adbc_types;
IF DB_ID('adbc odd') IS NOT NULL DROP DATABASE [adbc odd];
CREATE DATABASE adbc_types;
CREATE DATABASE [adbc odd];
GO
USE adbc_types;
GO
CREATE TABLE types_all (id INT NOT NULL PRIMARY KEY, bo BIT, ti TINYINT, si SMALLINT, bi BIGINT, de DECIMAL(10,2), d18 DECIMAL(18,6), d38 DECIMAL(38,10), mo MONEY, sm SMALLMONEY, r REAL, dp FLOAT, c CHAR(5), v VARCHAR(100), vm VARCHAR(MAX), nc NCHAR(5), nv NVARCHAR(100), nm NVARCHAR(MAX), ms_text TEXT, ms_ntext NTEXT, da DATE, t0 TIME(0), t3 TIME(3), t6 TIME(6), t7 TIME, dt DATETIME, sd SMALLDATETIME, d0 DATETIME2(0), d2 DATETIME2(6), ms_d7 DATETIME2, o0 DATETIMEOFFSET(0), o6 DATETIMEOFFSET(6), ms_o7 DATETIMEOFFSET, u UNIQUEIDENTIFIER, b BINARY(4), vb VARBINARY(100), vbm VARBINARY(MAX), im IMAGE, ms_xml XML, ms_rowversion ROWVERSION, ms_variant SQL_VARIANT, g GEOMETRY, gg GEOGRAPHY);
INSERT INTO types_all (id, bo, ti, si, bi, de, d18, d38, mo, sm, r, dp, c, v, vm, nc, nv, nm, ms_text, ms_ntext, da, t0, t3, t6, t7, dt, sd, d0, d2, ms_d7, o0, o6, ms_o7, u, b, vb, vbm, im, ms_xml, ms_variant, g, gg) VALUES
(1, 1, 255, -32768, -9223372036854775808, -12345678.90, 123456789012.000001, 1234567890123456789012345678.0123456789, -922337203685477.5808, 214748.3647, 1.5, 2.718281828459045, 'ab', 'it''s \ 100%', 'max', N'ñ', N'it''s \ ñandú 🦆', N'max 🦆', 'text', N'ntext ñ', '0001-01-01', '23:59:59', '23:59:59.123', '23:59:59.123456', '23:59:59.1234567', '1753-01-01 00:00:00', '1900-01-01 00:01', '0001-01-01 00:00:00', '2024-02-29 13:45:30.123456', '9999-12-31 23:59:59.9999999', '2024-02-29 13:45:30 +09:00', '2024-02-29 13:45:30.123456 -03:30', '2024-02-29 13:45:30.1234567 +09:00', '6F9619FF-8B86-D011-B42D-00C04FC964FF', 0x00FF, 0x00FF10, 0x0102, 0x03, N'<a b="1">ñ</a>', CAST(CAST(12.50 AS DECIMAL(5,2)) AS SQL_VARIANT), geometry::STGeomFromText('POINT(1 2)', 0), geography::Point(47.6, -122.3, 4326)),
(2, 0, 0, 32767, 9223372036854775807, 0.01, -0.000001, -0.0000000001, 0.0001, -0.01, -0.25, -1e300, '', '', '', '', '', '', '', '', '9999-12-31', '00:00:00', '00:00:00', '00:00:00', '00:00:00', '9999-12-31 23:59:59.997', '2079-06-06 23:59', '1969-12-31 23:59:59', '1969-12-31 23:59:59.999999', '1969-12-31 23:59:59.9999999', '1969-12-31 23:59:59 +00:00', '1969-12-31 23:59:59.999999 +00:00', '1969-12-31 23:59:59.9999999 +00:00', '00000000-0000-0000-0000-000000000000', 0x, 0x, 0x, 0x, N'', CAST(N'ñandú' AS SQL_VARIANT), geometry::STGeomFromText('POLYGON((0 0, 1 0, 1 1, 0 0))', 4326), geography::STGeomFromText('LINESTRING(0 0, 1 1)', 4326));
INSERT INTO types_all (id) VALUES (3);
CREATE TABLE [odd na]]me] ([select] NVARCHAR(20) NOT NULL, [quo"te] NVARCHAR(20), [sp ace] INT NOT NULL, [br]]ack] INT, PRIMARY KEY ([sp ace], [select]));
INSERT INTO [odd na]]me] VALUES (N'x', N'1', 1, 5), (N'y''z', N'back\slash', 2, NULL);
-- The driver cannot read this type
CREATE TABLE t_hierarchyid (id INT PRIMARY KEY, h HIERARCHYID);
INSERT INTO t_hierarchyid VALUES (1, '/1/2/');
CREATE TABLE empty_t (a INT, b NVARCHAR(10));
WITH d AS (SELECT n FROM (VALUES (0), (1), (2), (3), (4), (5), (6), (7), (8), (9)) d(n)), n AS (SELECT a.n + 10 * b.n + 100 * c.n + 1000 * d.n + 10000 * e.n AS id FROM d a, d b, d c, d d, d e) SELECT id, id / CAST(7 AS FLOAT) AS dbl, CONCAT('name ', id) AS name, DATEADD(day, id % 1000, CAST('2020-01-01' AS DATE)) AS d, CASE WHEN id % 10 = 0 THEN NULL ELSE id END AS nul INTO wide_100k FROM n;
ALTER TABLE wide_100k ALTER COLUMN id INT NOT NULL;
ALTER TABLE wide_100k ADD PRIMARY KEY (id);
GO
CREATE VIEW v_wide AS SELECT id, name FROM wide_100k WHERE id < 1000;
GO
CREATE SCHEMA other;
GO
-- The names of a column's own types, and values that change while they are read
CREATE TABLE other.types_all (id BIGINT IDENTITY(5, 5) PRIMARY KEY, name SYSNAME, twice AS id * 2);
INSERT INTO other.types_all (name) VALUES (N'one'), (N'two');
GO
USE [adbc odd];
GO
CREATE TABLE t (id INT PRIMARY KEY, v NVARCHAR(10));
INSERT INTO t VALUES (1, N'odd');
GO
