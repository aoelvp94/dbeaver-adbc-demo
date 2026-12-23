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

import java.util.Collection;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.stream.Collectors;

/**
 * A STRUCT or MAP value. DBeaver prints it with {@code toString()} in the grid, the value panel and exports, so binary
 * values inside it are written as hex here instead of as Java object references.
 */
final class NestedMap<K, V> extends LinkedHashMap<K, V> {

    // Same limit as DBeaver's own default display of a byte[]
    private static final int MAX_BINARY_LENGTH = 2000;

    @Override
    public String toString() {
        return entrySet().stream()
            .map(e -> format(e.getKey()) + "=" + format(e.getValue()))
            .collect(Collectors.joining(", ", "{", "}"));
    }

    private static String format(Object value) {
        if (value instanceof byte[] bytes) {
            String hex = HexFormat.of().withUpperCase().formatHex(bytes, 0, Math.min(bytes.length, MAX_BINARY_LENGTH));
            return bytes.length > MAX_BINARY_LENGTH ? hex + "..." : hex;
        } else if (value instanceof Collection<?> list) {
            return list.stream().map(NestedMap::format).collect(Collectors.joining(", ", "[", "]"));
        }
        return String.valueOf(value);
    }
}
