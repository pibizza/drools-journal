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

import org.drools.journal.api.JournalRecord;
import org.drools.journal.api.JournalScanner;
import org.drools.journal.api.JournalStorage;
import org.drools.journal.api.ModifyLambdaRegistry;
import org.drools.journal.api.ObjectStorageStrategy;
import org.drools.journal.api.RuleMatchRecord;
import org.drools.journal.api.SafepointRecord;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

// NOT thread-safe — Drools sessions fire on a single thread
public class RestoreEngine {

    public record PendingTmsLink(long factHandleId, long justifyingRuleMatchId) {}

    // lastRuleMatchId is the highest match id the journal holds (fired or deleted): match ids
    // journaled after the restart continue from it, so they never collide with restored ones.
    // lastFactId is the same for fact ids (alive or dead).
    public record ScanResult(Map<Long, Object> survivingFacts,
                      List<RuleMatchRecord> firedMatches,
                      List<PendingTmsLink> pendingTmsLinks,
                      Map<Long, RuleMatchRecord> firedMatchesById,
                      long lastRuleMatchId,
                      long lastFactId) {}
    
    private final JournalStorage journal;
    private final ModifyLambdaRegistry lambdaRegistry;
    private final ObjectStorageStrategy strategy;

    public RestoreEngine(final JournalStorage journal, final ModifyLambdaRegistry lambdaRegistry) {
        this(journal, lambdaRegistry, new EmbedStrategy());
    }

    RestoreEngine(final JournalStorage journal, final ModifyLambdaRegistry lambdaRegistry,
                  final ObjectStorageStrategy strategy) {
        this.journal = journal;
        this.lambdaRegistry = lambdaRegistry;
        this.strategy = strategy;
    }

    public ScanResult scan() {
        try (JournalScanner scanner = journal.scan(0)) {
            return scan(scanner);
        }
    }

    /**
     * Replays the records up to the last {@link SafepointRecord}. Records after it are
     * discarded: an unsealed page is never restored (ADR-0006). The storage already
     * guarantees that by never returning unsealed pages; this is the second check, in
     * case a backend gets it wrong.
     */
    ScanResult scan(final JournalScanner scanner) {
    	ScanCursor cursor = new ScanCursor(lambdaRegistry, strategy);
        List<JournalRecord> pendingRecords = new ArrayList<>();
        List<String> pendingPageIds = new ArrayList<>();
        while (scanner.hasNext()) {
            JournalRecord record = scanner.next();
            pendingRecords.add(record);
            pendingPageIds.add(scanner.currentPageId());
            if (record instanceof SafepointRecord) {
                for (int i = 0; i < pendingRecords.size(); i++) {
                    cursor.move(pendingRecords.get(i), pendingPageIds.get(i));
                }
                pendingRecords.clear();
                pendingPageIds.clear();
            }
        }
        // Whatever is still pending came after the last safepoint: discarded.
        return cursor.getScanResult();
    }

}
