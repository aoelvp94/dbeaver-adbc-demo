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

import org.apache.arrow.vector.BigIntVector;
import org.apache.arrow.vector.DecimalVector;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.IntVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.jkiss.dbeaver.Log;

import java.util.List;

/**
 * Decimals of 4 or 8 bytes, as the MySQL driver sends them. Arrow Java takes all decimals for 16 bytes
 * (https://github.com/apache/arrow-java/issues/1228): it finds the buffer of a batch too small and copies it to a larger
 * one, which fails with 4 bytes and more than 512 rows. A vector of whole numbers of the right size, with the field of the
 * decimal, takes the buffer as it is. {@link ArrowValues} goes by the field.
 */
public final class ShortDecimals {

    private static final Log log = Log.getLog(ShortDecimals.class);

    private ShortDecimals() {
    }

    /** Replaces the vectors of these columns. Call it before the first batch is loaded. */
    @SuppressWarnings("unchecked")
    public static void prepare(VectorSchemaRoot root) {
        List<FieldVector> vectors = null;
        for (int i = 0; i < root.getFieldVectors().size(); i++) {
            FieldVector vector = root.getVector(i);
            if (vector instanceof DecimalVector && vector.getField().getType() instanceof ArrowType.Decimal type && type.getBitWidth() < 128) {
                try {
                    if (vectors == null) {
                        // The reader makes the vectors from the schema and has no way to choose others
                        java.lang.reflect.Field list = VectorSchemaRoot.class.getDeclaredField("fieldVectors");
                        list.setAccessible(true);
                        vectors = (List<FieldVector>) list.get(root);
                    }
                    vectors.set(i, type.getBitWidth() == 32
                        ? new IntVector(vector.getField(), vector.getAllocator())
                        : new BigIntVector(vector.getField(), vector.getAllocator()));
                    vector.close();
                } catch (ReflectiveOperationException | RuntimeException e) {
                    log.debug("Cannot replace the vector of a short decimal", e);
                    return;
                }
            }
        }
    }
}
