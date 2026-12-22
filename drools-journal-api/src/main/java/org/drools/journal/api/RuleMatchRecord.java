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
package org.drools.journal.api;

/**
 * Written when a rule activation fires. The {@code id} is the surrogate key
 * referenced by logical {@link InsertRecord}s to identify their justifying
 * activation.
 *
 * <p>{@code justifiedFactHandleIds} lists every logical fact this firing justifies.
 * It is the only place a <em>further</em> justification is recorded: when a match
 * logically inserts an object equal to an existing logical fact, the TMS adds the
 * justification without an insert event, so no {@link InsertRecord} is written.
 *
 * @param id                     auto-incrementing session-scoped counter assigned at write time
 * @param packageName            package namespace of the rule that fired
 * @param ruleName               name of the rule that fired
 * @param factHandleIds          tuple of fact handle IDs that matched the rule's conditions
 * @param justifiedFactHandleIds IDs of the logical facts this firing justifies; empty if none
 */
public record RuleMatchRecord(
        long id,
        String packageName,
        String ruleName,
        long[] factHandleIds,
        long[] justifiedFactHandleIds) implements JournalRecord {

    private static final long[] NONE = new long[0];

    /** A firing that justifies no logical fact. */
    public RuleMatchRecord(final long id, final String packageName, final String ruleName,
                           final long[] factHandleIds) {
        this(id, packageName, ruleName, factHandleIds, NONE);
    }
}
