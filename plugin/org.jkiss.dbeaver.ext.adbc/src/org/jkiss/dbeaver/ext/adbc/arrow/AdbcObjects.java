/*
 * DBeaver - Universal Database Manager
 * Copyright (C) 2010-2026 DBeaver Corp and others
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.jkiss.dbeaver.ext.adbc.arrow;

import org.apache.arrow.adbc.core.AdbcConnection;
import org.apache.arrow.adbc.core.AdbcException;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.complex.ListVector;
import org.apache.arrow.vector.ipc.ArrowReader;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Reads the nested result of {@code AdbcConnectionGetObjects} down to table level.
 */
public final class AdbcObjects {

    public record TableInfo(String name, String type) {
    }

    public record SchemaInfo(String name, List<TableInfo> tables) {
    }

    public record CatalogInfo(String name, List<SchemaInfo> schemas) {
    }

    private AdbcObjects() {
    }

    public static List<CatalogInfo> readTables(AdbcConnection connection) throws AdbcException, IOException {
        List<CatalogInfo> result = new ArrayList<>();
        try (ArrowReader reader = connection.getObjects(AdbcConnection.GetObjectsDepth.TABLES, null, null, null, null, null)) {
            while (reader.loadNextBatch()) {
                VectorSchemaRoot root = reader.getVectorSchemaRoot();
                ArrowColumnReader catalogName = ArrowValues.reader(root.getVector("catalog_name"));
                ListVector schemas = (ListVector) root.getVector("catalog_db_schemas");
                for (int row = 0; row < root.getRowCount(); row++) {
                    List<SchemaInfo> schemaInfos = new ArrayList<>();
                    List<?> schemaList = schemas.isNull(row) ? List.of() : schemas.getObject(row);
                    for (Object schemaObj : schemaList) {
                        Map<?, ?> schema = (Map<?, ?>) schemaObj;
                        List<TableInfo> tables = new ArrayList<>();
                        Object tableList = schema.get("db_schema_tables");
                        if (tableList instanceof List<?> list) {
                            for (Object tableObj : list) {
                                Map<?, ?> table = (Map<?, ?>) tableObj;
                                tables.add(new TableInfo(str(table.get("table_name")), str(table.get("table_type"))));
                            }
                        }
                        schemaInfos.add(new SchemaInfo(str(schema.get("db_schema_name")), tables));
                    }
                    result.add(new CatalogInfo((String) catalogName.read(row), schemaInfos));
                }
            }
        }
        return result;
    }

    private static String str(Object value) {
        return value == null ? null : value.toString();
    }
}
