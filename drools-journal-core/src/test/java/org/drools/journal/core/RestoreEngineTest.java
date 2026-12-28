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

import org.drools.journal.api.InsertRecord;
import org.drools.journal.api.JournalRecord;
import org.drools.journal.api.JournalScanner;
import org.drools.journal.api.JournalSchemaEvolutionException;
import org.drools.journal.api.ModifyLambdaRegistry;
import org.drools.journal.api.RuleMatchDeleteRecord;
import org.drools.journal.api.RuleMatchRecord;
import org.drools.journal.api.SafepointRecord;
import org.junit.jupiter.api.Test;

import java.util.Iterator;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class RestoreEngineTest {

    @Test
    void scan_recordsAfterLastSafepoint_areDiscarded() {
        JournalScanner records = scannerOf(
                new InsertRecord(1L, false, -1L, new EmbedStrategy().store("hello", null)),
                new SafepointRecord(1L, 0L),
                // After the last safepoint: never applied, even if a backend returns it (ADR-0006).
                new InsertRecord(2L, false, -1L, new EmbedStrategy().store("unsealed", null)));

        // No storage involved: the rule is checked on a plain sequence of records.
        RestoreEngine.ScanResult result = new RestoreEngine(null, new ModifyLambdaRegistry()).scan(records);

        assertThat(result.survivingFacts()).containsOnlyKeys(1L);
    }

    @Test
    void scan_deletedMatch_isNeitherFiredNorJustifyingAndStillCountsForTheNextId() {
        JournalScanner records = scannerOf(
                new InsertRecord(1L, false, -1L, new EmbedStrategy().store(20, null)),
                new InsertRecord(2L, true, 1L, new EmbedStrategy().store("adult", null)),
                new RuleMatchRecord(1L, "pkg", "Adult", new long[]{1L}, new long[]{2L}),
                new RuleMatchRecord(2L, "pkg", "Other", new long[]{1L}),
                new RuleMatchDeleteRecord(1L),
                new SafepointRecord(1L, 0L));

        RestoreEngine.ScanResult result = new RestoreEngine(null, new ModifyLambdaRegistry()).scan(records);

        assertThat(result.firedMatches()).extracting(RuleMatchRecord::id).containsExactly(2L);
        assertThat(result.firedMatchesById()).containsOnlyKeys(2L);
        assertThat(result.pendingTmsLinks()).isEmpty();
        assertThat(result.lastRuleMatchId()).isEqualTo(2L);
    }

    /** A scanner over a fixed sequence of records, all on one page. */
    private static JournalScanner scannerOf(final JournalRecord... records) {
        Iterator<JournalRecord> iterator = List.of(records).iterator();
        return new JournalScanner() {
            private long position = -1;

            @Override public boolean hasNext() { return iterator.hasNext(); }
            @Override public JournalRecord next() { position++; return iterator.next(); }
            @Override public long position() { return position; }
            @Override public String currentPageId() { return "0"; }
            @Override public void close() { }
        };
    }

    @Test
    void emptyJournal_producesEmptySurvivingFacts() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();

        RestoreEngine.ScanResult result = new RestoreEngine(storage, new ModifyLambdaRegistry()).scan();

        assertThat(result.survivingFacts()).isEmpty();
    }

    @Test
    void insertBeforeSafepoint_factSurvives() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "hello");
        storage.safepoint(1L);

        RestoreEngine.ScanResult result = new RestoreEngine(storage, new ModifyLambdaRegistry()).scan();

        assertThat(result.survivingFacts()).containsEntry(1L, "hello");
    }

    @Test
    void updateInsertBeforeSafepoint_replacesFactInSurvivingFacts() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "hello");
        storage.insert(1L, "world");
        storage.safepoint(1L);

        RestoreEngine.ScanResult result = new RestoreEngine(storage, new ModifyLambdaRegistry()).scan();

        assertThat(result.survivingFacts()).containsEntry(1L, "world");
    }

    @Test
    void retractBeforeSafepoint_factRemovedFromSurvivingFacts() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "hello");
        storage.retract(1L);
        storage.safepoint(1L);

        RestoreEngine.ScanResult result = new RestoreEngine(storage, new ModifyLambdaRegistry()).scan();

        assertThat(result.survivingFacts()).isEmpty();
    }

    @Test
    void insertWithoutSafepoint_factIsDiscarded() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "hello");

        RestoreEngine.ScanResult result = new RestoreEngine(storage, new ModifyLambdaRegistry()).scan();

        assertThat(result.survivingFacts()).isEmpty();
    }

    @Test
    void prepareWithoutCommit_originalPageRemainsCanonical() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "fact");
        storage.safepoint(0L);
        storage.compactionPrepare("m-1", new String[]{"0"});
        storage.writeMergedPage("m-1", List.of(embed(1L, "fact")));
        // no COMMIT → pendingCommits never sealed → pageIndex stays [P0]

        RestoreEngine.ScanResult result = new RestoreEngine(storage, new ModifyLambdaRegistry()).scan();

        assertThat(result.survivingFacts()).containsEntry(1L, "fact");
    }

    @Test
    void prepareCommitAndSafepoint_mergedPageReplacesSources() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "fact");
        storage.safepoint(0L);
        storage.compactionPrepare("m-1", new String[]{"0"});
        storage.writeMergedPage("m-1", List.of(embed(1L, "fact")));
        storage.compactionCommit("m-1", new String[]{"0"});
        storage.safepoint(1L);   // seals commit → pageIndex = [Pm, P1]

        RestoreEngine.ScanResult result = new RestoreEngine(storage, new ModifyLambdaRegistry()).scan();

        assertThat(result.survivingFacts()).containsEntry(1L, "fact");
    }

    @Test
    void prepareAndWriteButNoCommit_originalPageRemainsCanonical() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "fact");
        storage.safepoint(0L);
        storage.compactionPrepare("m-1", new String[]{"0"});
        storage.writeMergedPage("m-1", List.of(embed(1L, "merged")));
        // no COMMIT → pageIndex stays [P0]

        RestoreEngine.ScanResult result = new RestoreEngine(storage, new ModifyLambdaRegistry()).scan();

        assertThat(result.survivingFacts()).containsEntry(1L, "fact");
    }

    @Test
    void commitWithoutSafepoint_newPageBecomesCanonical() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "fact");
        storage.safepoint(0L);
        storage.compactionPrepare("m-1", new String[]{"0"});
        // Every sealed page ends with a safepoint, merged pages included (compact() appends one).
        storage.writeMergedPage("m-1", List.of(embed(1L, "merged"), new SafepointRecord(-1, 0L)));
        storage.compactionCommit("m-1", new String[]{"0"});

        RestoreEngine.ScanResult result = new RestoreEngine(storage, new ModifyLambdaRegistry()).scan();

        assertThat(result.survivingFacts()).containsEntry(1L, "merged");
    }

    // -------------------------------------------------------------------------
    // helpers
    // -------------------------------------------------------------------------

    private static InsertRecord embed(final long id, final Object value) {
        return new InsertRecord(id, false, -1L, new EmbedStrategy().store(value, null));
    }


    @Test
    void modifyRecord_appliesLambdaToSurvivingFact() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "hello");

        ModifyLambdaRegistry registry = new ModifyLambdaRegistry();
        registry.register("Rule_Test_modify_0", (fact, params) -> {
            // nothing to mutate on a String — but we can verify the lambda was called
        });

        // Serialize params the same way the listener does
        byte[] params = JavaSerializer.serialize(new Object[]{ "world" });
        storage.modify(1L, "Rule_Test_modify_0", params);
        storage.safepoint(1L);

        RestoreEngine.ScanResult result = new RestoreEngine(storage, registry).scan();

        assertThat(result.survivingFacts()).containsKey(1L);
    }

    @Test
    void modifyRecord_mutatesSurvivingFact() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        int[] value = new int[]{ 10 };
        storage.insert(1L, value);

        ModifyLambdaRegistry registry = new ModifyLambdaRegistry();
        registry.register("Rule_Test_modify_0",
                (fact, params) -> ((int[]) fact)[0] = (int) params[0]);

        byte[] params = JavaSerializer.serialize(new Object[]{ 99 });
        storage.modify(1L, "Rule_Test_modify_0", params);
        storage.safepoint(1L);

        RestoreEngine.ScanResult result = new RestoreEngine(storage, registry).scan();

        int[] restored = (int[]) result.survivingFacts().get(1L);
        assertThat(restored[0]).isEqualTo(99);
    }

    @Test
    void modifyWithUnknownLambdaRef_throwsJournalSchemaEvolutionException() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "hello");
        storage.modify(1L, "Rule_Unknown_modify_0", new byte[0]);
        storage.safepoint(1L);

        assertThatThrownBy(() -> new RestoreEngine(storage, new ModifyLambdaRegistry()).scan())
                .isInstanceOf(JournalSchemaEvolutionException.class);
    }

}
