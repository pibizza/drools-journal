/*
 * Copyright (c) 2026 Drools Journal Authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.drools.journal.core;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Collectors;

import org.drools.journal.api.EmbeddedPayload;
import org.drools.journal.api.ExternalRef;
import org.drools.journal.api.InsertRecord;
import org.drools.journal.api.JournalRecord;
import org.drools.journal.api.JournalStorage;
import org.drools.journal.api.ModifyRecord;
import org.drools.journal.api.Payload;
import org.drools.journal.api.RetractRecord;
import org.drools.journal.api.RuleMatchDeleteRecord;
import org.drools.journal.api.RuleMatchRecord;
import org.drools.journal.api.SafepointRecord;
import org.drools.journal.api.UpdateRecord;

/**
 * Renders a {@link JournalStorage} as a human-readable multiline string for use
 * in golden-output test assertions. One line per record; non-deterministic fields
 * (e.g. timestamps) are omitted.
 */
public final class JournalPrinter {

    private JournalPrinter() {}

    public static String print(List<JournalRecord> records) {
        StringBuilder sb = new StringBuilder();
        for (JournalRecord record: records) {
            sb.append(render(record)).append('\n');
        }
        return sb.toString();
    }

    private static String render(final JournalRecord record) {
        if (record instanceof InsertRecord r)            return renderInsert(r);
        if (record instanceof RetractRecord r)           return "RETRACT  id=" + r.factHandleId();
        if (record instanceof UpdateRecord r)            return "UPDATE  id=" + r.factHandleId() + "  " + renderPayload(r.payload());
        if (record instanceof RuleMatchRecord r)         return renderMatch(r);
        if (record instanceof RuleMatchDeleteRecord r)   return "MATCH-DELETE  id=" + r.ruleMatchId();
        if (record instanceof SafepointRecord r)         return "SAFEPOINT  seq=" + r.sequenceNo();
        if (record instanceof ModifyRecord r)            return "MODIFY  id=" + r.factHandleId() + "  lambda=" + r.lambdaClassRef();
        return "UNKNOWN  " + record.getClass().getSimpleName();
    }

    private static String renderInsert(final InsertRecord r) {
        StringBuilder sb = new StringBuilder("INSERT  id=").append(r.factHandleId());
        if (r.logical()) {
            sb.append("  logical  justifiedBy=").append(r.justifyingRuleMatchId());
        }
        sb.append("  ").append(renderPayload(r.payload()));
        return sb.toString();
    }

    private static String renderMatch(final RuleMatchRecord r) {
        String line = "MATCH  id=" + r.id() + "  pkg=" + r.packageName() + "  rule=" + r.ruleName()
                + "  facts=" + renderIds(r.factHandleIds());
        if (r.justifiedFactHandleIds().length > 0) {
            line += "  justifies=" + renderIds(r.justifiedFactHandleIds());
        }
        return line;
    }

    private static String renderIds(final long[] ids) {
        return Arrays.stream(ids)
                .mapToObj(Long::toString)
                .collect(Collectors.joining(",", "[", "]"));
    }

    private static String renderPayload(final Payload payload) {
        if (payload instanceof EmbeddedPayload p) {
            try (ObjectInputStream ois = new ObjectInputStream(new ByteArrayInputStream(p.bytes()))) {
                Object obj = ois.readObject();
                return obj.getClass().getSimpleName() + "(" + obj + ")";
            } catch (IOException | ClassNotFoundException e) {
                return "EmbeddedPayload(unreadable)";
            }
        }
        if (payload instanceof ExternalRef p) {
            return "ExternalRef(" + simpleClassName(p.typeName()) + "," + p.dbKey() + ")";
        }
        return payload.getClass().getSimpleName();
    }

    private static String simpleClassName(final String fqn) {
        int dot = fqn.lastIndexOf('.');
        return dot >= 0 ? fqn.substring(dot + 1) : fqn;
    }
}
