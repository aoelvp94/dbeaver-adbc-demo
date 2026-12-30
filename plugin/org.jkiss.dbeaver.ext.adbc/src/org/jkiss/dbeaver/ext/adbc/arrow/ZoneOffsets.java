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

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.zone.ZoneOffsetTransition;
import java.time.zone.ZoneRules;

/**
 * Converts instants to the time of a zone. Remembers between which seconds the last offset is valid, as looking it up is
 * slow and the values of a column are often from the same months.
 */
final class ZoneOffsets {

    // Finding the two ends takes longer than the offset alone. If it happens this often, the values are too far apart
    private static final int MAX_SEARCHES = 100;

    private final ZoneRules rules;
    private int searches;
    private ZoneOffset offset;
    // The offset is valid from the first second up to, but not including, the last one
    private long from;
    private long to;

    ZoneOffsets(ZoneId zone) {
        rules = zone.getRules();
    }

    OffsetDateTime toDateTime(long second, int nano) {
        if (second < from || second >= to) {
            find(second);
        }
        return OffsetDateTime.of(LocalDateTime.ofEpochSecond(second, nano, offset), offset);
    }

    private void find(long second) {
        Instant instant = Instant.ofEpochSecond(second);
        offset = rules.getOffset(instant);
        if (rules.isFixedOffset()) {
            from = Long.MIN_VALUE;
            to = Long.MAX_VALUE;
        } else if (searches++ < MAX_SEARCHES) {
            // One second later, as a transition at this very second counts too
            ZoneOffsetTransition previous = rules.previousTransition(instant.plusSeconds(1));
            ZoneOffsetTransition next = rules.nextTransition(instant);
            from = previous == null ? Long.MIN_VALUE : previous.toEpochSecond();
            to = next == null ? Long.MAX_VALUE : next.toEpochSecond();
        } else {
            from = 0;
            to = 0;
        }
    }
}
