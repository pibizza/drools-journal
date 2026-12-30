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
import org.drools.journal.api.ModifyLambdaRegistry;
import org.drools.journal.api.ModifyRecord;
import org.drools.journal.api.RetractRecord;
import org.drools.journal.api.RuleMatchDeleteRecord;
import org.drools.journal.api.RuleMatchRecord;
import org.drools.journal.api.UpdateRecord;
import org.junit.jupiter.api.Disabled;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;

class CompactionCorrectnessTest {

    @Test
    void compact_phase1_writesPrepareRecord() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "a");
        storage.safepoint(0);
        storage.retract(1L);
        storage.safepoint(1);

        CompactionCoordinator.onDemand(storage).compact(Set.of("0", "1"));

        assertThat(storage.livePageIds()).hasSize(1);
        assertThat(storage.retiredPageIds()).hasSize(2).containsExactlyInAnyOrder("0", "1");
    }

    @Test
    void compact_phase2_mergedPage_containsOnlyLiveFacts() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        // Page "0": 4 inserts, 3 later retracted → liveCount=1/totalCount=4 → 25%, sparse
        storage.insert(1L, "live");
        storage.insert(2L, "dead"); 
        storage.insert(3L, "dead"); 
        storage.insert(4L, "dead");
        storage.safepoint(0);
        // Page "1": 3 retracts → liveCount=0/totalCount=3 → 0%, sparse
        storage.retract(2L); 
        storage.retract(3L); 
        storage.retract(4L);
        storage.safepoint(1);

        CompactionCoordinator.onDemand(storage).compact(Set.of("0", "1"));

        // Fact 1 (live) appears only in Pm. The scanner returns ONLY live pages.
        // Facts 2, 3 and 4 lived and died in the run: no record of them survives.
        List<JournalRecord> records = drainAll(storage);
        assertThat(recordsOfFact(records, 1L)).hasExactlyElementsOfTypes(InsertRecord.class);
        assertThat(recordsOfFact(records, 2L)).isEmpty();
        assertThat(recordsOfFact(records, 3L)).isEmpty();
        assertThat(recordsOfFact(records, 4L)).isEmpty();
    }

    @Test
    void compact_restoreShowsOnlyLiveFacts() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        // Page "0": 4 inserts, 3 later retracted → 25% live, sparse
        storage.insert(1L, "live");
        storage.insert(2L, "dead"); 
        storage.insert(3L, "dead"); 
        storage.insert(4L, "dead");
        storage.safepoint(0);
        // Page "1": retract those 3 → 0% live, sparse
        storage.retract(2L); 
        storage.retract(3L); 
        storage.retract(4L);
        storage.safepoint(1);

        CompactionCoordinator.onDemand(storage).compact(Set.of("0", "1"));

        RestoreEngine.ScanResult result = new RestoreEngine(storage, new ModifyLambdaRegistry()).scan();
        assertThat(result.survivingFacts()).hasSize(1);
        assertThat(result.survivingFacts()).containsKey(1L);
    }

    @Test
    void compact_liveFactWithFiredMatch_preservesRuleMatchRecord() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        // Page "0": fact 1 inserted and a rule fired against it — the fact stays live.
        storage.insert(1L, "live");
        storage.ruleMatch(1L, "org.example", "MyRule", new long[]{1L});
        storage.safepoint(0);

        // Force-merge the page directly to isolate the merge step from selection.
        CompactionCoordinator.onDemand(storage).compact(Set.of("0"));

        // Fact 1 is still live, so the match that already fired against it is NOT dead and
        // must survive the merge (spec §7.4). Otherwise restore's already-fired set is empty,
        // the rule re-fires on restore, and its consequence re-executes.
        RestoreEngine.ScanResult result = new RestoreEngine(storage, new ModifyLambdaRegistry()).scan();
        assertThat(result.firedMatches()).hasSize(1);
    }

    @Test
    void compact_liveLogicalFact_preservesJustifyingMatch() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        // Page "0": non-logical fact 1 fires a rule (match id 100) which logically inserts
        // fact 2. All three are live.
        storage.insert(1L, "support");
        storage.ruleMatch(100L, "org.example", "LogicalInserter", new long[]{1L});
        storage.insertLogical(2L, new EmbedStrategy().store("derived", null), 100L);
        storage.safepoint(0);

        CompactionCoordinator.onDemand(storage).compact(Set.of("0"));

        // Both facts are live, so the justifying match must survive — otherwise restore cannot
        // resolve the TMS link (firedMatchesById.get(100) would be null) and the logical fact
        // would be orphaned.
        RestoreEngine.ScanResult result = new RestoreEngine(storage, new ModifyLambdaRegistry()).scan();
        assertThat(result.survivingFacts()).containsOnlyKeys(1L, 2L);
        assertThat(result.firedMatchesById()).containsKey(100L);
        assertThat(result.pendingTmsLinks())
                .anySatisfy(link -> {
                    assertThat(link.factHandleId()).isEqualTo(2L);
                    assertThat(link.justifyingRuleMatchId()).isEqualTo(100L);
                });
    }

    @Test
    void compact_retractedFactWithFiredMatch_dropsRuleMatchRecord() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        // Page "0": fact 1 inserted, a rule fired against it.
        storage.insert(1L, "doomed");
        storage.ruleMatch(1L, "org.example", "MyRule", new long[]{1L});
        storage.safepoint(0);
        // Page "1": fact 1 retracted — the match tuple can never re-form.
        storage.retract(1L);
        storage.safepoint(1);

        CompactionCoordinator.onDemand(storage).compact(Set.of("0", "1"));

        // The fact is dead, so its match is dead weight and must be dropped — nothing about
        // fact 1 should survive, and restore must carry no already-fired entry for it.
        RestoreEngine.ScanResult result = new RestoreEngine(storage, new ModifyLambdaRegistry()).scan();
        assertThat(result.survivingFacts()).isEmpty();
        assertThat(result.firedMatches()).isEmpty();
    }

    @Test
    void compact_deletedMatchWithItsDeleteInTheRun_dropsBoth() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        // Page "0": fact 1 live, a rule fired against it.
        storage.insert(1L, "live");
        storage.ruleMatch(1L, "org.example", "MyRule", new long[]{1L});
        storage.safepoint(0);
        // Page "1": the match died (e.g. a modify made its tuple false) while fact 1 stays live.
        storage.ruleMatchDelete(1L);
        storage.safepoint(1);

        CompactionCoordinator.onDemand(storage).compact(Set.of("0", "1"));

        // The match is dead even though its fact is live, and its delete has nothing left to
        // delete: neither is carried.
        List<JournalRecord> records = drainAll(storage);
        assertThat(records).noneMatch(r -> r instanceof RuleMatchRecord || r instanceof RuleMatchDeleteRecord);
        RestoreEngine.ScanResult result = new RestoreEngine(storage, new ModifyLambdaRegistry()).scan();
        assertThat(result.survivingFacts()).containsOnlyKeys(1L);
        assertThat(result.firedMatches()).isEmpty();
    }

    @Test
    void compact_deleteInTheRunOfMatchOutsideIt_carriesTheDelete() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        // Page "0" (not merged): fact 1 live, a rule fired against it.
        storage.insert(1L, "live");
        storage.ruleMatch(1L, "org.example", "MyRule", new long[]{1L});
        storage.safepoint(0);
        // Page "1": the match died.
        storage.ruleMatchDelete(1L);
        storage.safepoint(1);
        // Page "2": unrelated dead fact.
        storage.insert(2L, "dead");
        storage.retract(2L);
        storage.safepoint(2);

        CompactionCoordinator.onDemand(storage).compact(Set.of("1", "2"));

        // The match lives in page "0", outside the run: dropping its delete would bring the
        // match back to life on restore.
        assertThat(drainAll(storage)).contains(new RuleMatchDeleteRecord(1L));
        RestoreEngine.ScanResult result = new RestoreEngine(storage, new ModifyLambdaRegistry()).scan();
        assertThat(result.firedMatches()).isEmpty();
    }

    @Test
    void compact_retractInTheRunOfFactOutsideIt_factStaysRetracted() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        // Page "0" (not merged): fact 1 will be retracted, fact 2 stays live.
        storage.insert(1L, "retracted later");
        storage.insert(2L, "live");
        storage.safepoint(0);
        // Page "1": fact 1 retracted.
        storage.retract(1L);
        storage.safepoint(1);
        // Page "2": unrelated dead fact.
        storage.insert(3L, "dead");
        storage.retract(3L);
        storage.safepoint(2);

        CompactionCoordinator.onDemand(storage).compact(Set.of("1", "2"));

        // Fact 1's insert lives in page "0", outside the run: dropping its retract would bring
        // the fact back to life on restore. Fact 3 is born and dies in the run: it goes.
        List<JournalRecord> records = drainAll(storage);
        assertThat(recordsOfFact(records, 1L)).hasExactlyElementsOfTypes(InsertRecord.class, RetractRecord.class);
        assertThat(recordsOfFact(records, 3L)).isEmpty();
        RestoreEngine.ScanResult result = new RestoreEngine(storage, new ModifyLambdaRegistry()).scan();
        assertThat(result.survivingFacts()).containsOnlyKeys(2L);
    }

    @Test
    void compact_birthAndDeathOfFactInTheRun_dropsEveryRecordOfIt() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        // Page "0": fact 1 born and updated; fact 2 stays live.
        storage.insert(1L, "born");
        storage.update(1L, new EmbedStrategy().store("updated", null));
        storage.insert(2L, "live");
        storage.safepoint(0);
        // Page "1": fact 1 dies.
        storage.retract(1L);
        storage.safepoint(1);

        CompactionCoordinator.onDemand(storage).compact(Set.of("0", "1"));

        // Birth and death are both in the run: the whole lifecycle goes, the retract
        // included. A carried RETRACT 1 would be an orphan pointing at nothing.
        assertThat(recordsOfFact(drainAll(storage), 1L)).isEmpty();
        RestoreEngine.ScanResult result = new RestoreEngine(storage, new ModifyLambdaRegistry()).scan();
        assertThat(result.survivingFacts()).containsOnlyKeys(2L);
    }

    @Test
    void compact_birthInTheRunOfFactRetractedAfterIt_carriesTheInsert() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        // Page "0": fact 1 born (will die after the run); fact 2 stays live.
        storage.insert(1L, "retracted after the run");
        storage.insert(2L, "live");
        storage.safepoint(0);
        // Page "1": unrelated live fact.
        storage.insert(3L, "live");
        storage.safepoint(1);
        // Page "2" (not merged): fact 1 dies.
        storage.retract(1L);
        storage.safepoint(2);

        CompactionCoordinator.onDemand(storage).compact(Set.of("0", "1"));

        // Fact 1's death lies outside the run, so its lifecycle is not closed in the run:
        // the insert must be carried. Dropping it would leave RETRACT 1 in page "2" as an
        // orphan pointing at a birth that no longer exists.
        assertThat(recordsOfFact(drainAll(storage), 1L))
                .hasExactlyElementsOfTypes(InsertRecord.class, RetractRecord.class);
        RestoreEngine.ScanResult result = new RestoreEngine(storage, new ModifyLambdaRegistry()).scan();
        assertThat(result.survivingFacts()).containsOnlyKeys(2L, 3L);
    }

    @Test
    void compact_updateAndRetractInTheRunOfFactBornOutsideIt_carriesBoth() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        // Page "0" (not merged): fact 1 born with its old value; fact 2 stays live.
        storage.insert(1L, "A:20");
        storage.insert(2L, "live");
        storage.safepoint(0);
        // Page "1": fact 1 updated.
        storage.update(1L, new EmbedStrategy().store("A:15", null));
        storage.safepoint(1);
        // Page "2": fact 1 dies.
        storage.retract(1L);
        storage.safepoint(2);

        CompactionCoordinator.onDemand(storage).compact(Set.of("1", "2"));

        // The run holds fact 1's death but not its birth (an UPDATE is not a birth), so the
        // lifecycle is not closed in the run: UPDATE and RETRACT are both carried. Dropping
        // them would let INSERT 1 (A:20) in page "0" resurrect the fact with its old value.
        assertThat(recordsOfFact(drainAll(storage), 1L))
                .hasExactlyElementsOfTypes(InsertRecord.class, UpdateRecord.class, RetractRecord.class);
        RestoreEngine.ScanResult result = new RestoreEngine(storage, new ModifyLambdaRegistry()).scan();
        assertThat(result.survivingFacts()).containsOnlyKeys(2L);
    }

    @Test
    void compact_liveFactWithUpdateInTheRun_carriesTheUpdate() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        // Page "0": fact 1 born.
        storage.insert(1L, "original");
        storage.safepoint(0);
        // Page "1": fact 1 updated; it never dies.
        storage.update(1L, new EmbedStrategy().store("updated", null));
        storage.safepoint(1);

        CompactionCoordinator.onDemand(storage).compact(Set.of("0", "1"));

        // Fact 1 is alive, so its whole lifecycle is carried, the UPDATE included. Dropping
        // it would make restore replay only the insert and revert the fact to "original".
        assertThat(recordsOfFact(drainAll(storage), 1L))
                .hasExactlyElementsOfTypes(InsertRecord.class, UpdateRecord.class);
        RestoreEngine.ScanResult result = new RestoreEngine(storage, new ModifyLambdaRegistry()).scan();
        assertThat(result.survivingFacts()).containsOnly(Map.entry(1L, "updated"));
    }

    @Test
    void compact_liveFactWithModifyDelta_preservesModifyRecord() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        // Page "0": one live insert → liveCount=1/totalCount=1 → 100%, NOT sparse.
        storage.insert(1L, "original");
        storage.safepoint(0);
        // Page "1": one modify delta for the (still live) fact → liveCount=0/totalCount=1 → 0%, sparse.
        storage.modify(1L, "Rule_Test_modify_0", new byte[]{1});
        storage.safepoint(1);

        // The merging cycle selects sparse pages. The modify-only page looks sparse even
        // though fact 1 is live and its current state depends on that delta.
        CompactionCoordinator.onDemand(storage).runMergingCycle();

        // Fact 1 is live, so its modify delta must survive compaction — otherwise restore
        // replays only the original insert and the fact silently reverts to "original".
        List<JournalRecord> records = drainAll(storage);
        long modifyCount = records.stream()
                .filter(r -> r instanceof ModifyRecord mr && mr.factHandleId() == 1L)
                .count();
        assertThat(modifyCount).isEqualTo(1);
    }

    @Test
    void compact_insertModifyRetractLifecycle_leavesNoRecordOfDeadFact() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        // Full lifecycle of fact 1 in page "0": inserted, modified, then retracted.
        storage.insert(1L, "a");
        storage.modify(1L, "Rule_Test_modify_0", new byte[]{1});
        storage.retract(1L);
        storage.safepoint(0);

        CompactionCoordinator.onDemand(storage).compact(Set.of("0"));

        // The fact is dead, so NOTHING about it may survive — neither the original insert,
        // nor an orphan modify delta, nor an orphan retract. (Pins the other edge of the merge
        // contract: carrying state changes and retracts forward must not keep records of a
        // fact whose whole lifecycle is in the run.)
        assertThat(recordsOfFact(drainAll(storage), 1L)).isEmpty();
    }

    @Test
    void compact_mergedPageOfLiveFactWithModify_carriesModifyForward() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        // Page "0": fact 1 inserted then modified — both live, on the SAME page.
        storage.insert(1L, "original");
        storage.modify(1L, "Rule_Test_modify_0", new byte[]{1});
        storage.safepoint(0);

        // Force-merge the page directly to isolate the merge step from selection.
        CompactionCoordinator.onDemand(storage).compact(Set.of("0"));

        // The merge rebuilds the page from live facts. The live fact's modify delta must
        // be carried into the merged page — otherwise restore replays only the original
        // insert and the fact silently reverts to "original".
        List<JournalRecord> records = drainAll(storage);
        long modifyCount = records.stream()
                .filter(r -> r instanceof ModifyRecord mr && mr.factHandleId() == 1L)
                .count();
        assertThat(modifyCount).isEqualTo(1);
    }

    @Test
    void mergingCycle_sparsePagesSeparatedByLivePage_doesNotMergeAcrossTheGap() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "a"); storage.retract(1L); storage.safepoint(0); // page "0": sparse
        storage.insert(2L, "b"); storage.retract(2L); storage.safepoint(1); // page "1": sparse (contiguous with "0")
        storage.insert(3L, "c"); storage.safepoint(2);                      // page "2": live — the gap
        storage.insert(4L, "d"); storage.retract(4L); storage.safepoint(3); // page "3": sparse (isolated after the gap)

        CompactionCoordinator.onDemand(storage).runMergingCycle();

        // The contiguous sparse run {"0","1"} may be merged, but page "3" is separated from
        // it by the live page "2". Merging "3" into the same page would collapse records that
        // straddle a still-live page and reorder the journal, so it must never be compacted
        // across the gap.
        assertThat(storage.retiredPageIds()).contains("0", "1"); // contiguous run still compacts
        assertThat(storage.retiredPageIds()).doesNotContain("3"); // isolated page left alone
    }

    @Test
    void crashAfterPrepare_restoreUsesOriginalPages() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        // Page "0": 4 inserts, 3 later retracted → 25% live, sparse
        storage.insert(1L, "a");
        storage.insert(2L, "b"); storage.insert(3L, "c"); storage.insert(4L, "d");
        storage.safepoint(0);
        // Page "1": retract those 3 → 0% live, sparse
        storage.retract(2L); storage.retract(3L); storage.retract(4L);
        storage.safepoint(1);
        // Simulate crash after PREPARE — no COMMIT written
        storage.compactionPrepare("m-crash", new String[]{"0", "1"});

        RestoreEngine.ScanResult result = new RestoreEngine(storage, new ModifyLambdaRegistry()).scan();

        // Original pages are canonical — fact 1 survives
        assertThat(result.survivingFacts()).hasSize(1);
        assertThat(result.survivingFacts()).containsKey(1L);
    }

    @Test
    void twoSequentialCompactions_bothCorrect() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();

        // Round 1: fact 1 survives, facts 2-4 die
        storage.insert(1L, "keep");
        storage.insert(2L, "drop"); storage.insert(3L, "drop"); storage.insert(4L, "drop");
        storage.safepoint(0);
        storage.retract(2L); storage.retract(3L); storage.retract(4L);
        storage.safepoint(1);
        CompactionCoordinator.onDemand(storage).compact(Set.of("0", "1"));

        // Round 2: fact 5 survives, facts 6-8 die
        storage.insert(5L, "keep");
        storage.insert(6L, "drop"); storage.insert(7L, "drop"); storage.insert(8L, "drop");
        storage.safepoint(2);
        storage.retract(6L); storage.retract(7L); storage.retract(8L);
        storage.safepoint(3);
        CompactionCoordinator.onDemand(storage).compact(Set.of("2", "3"));

        RestoreEngine.ScanResult result = new RestoreEngine(storage, new ModifyLambdaRegistry()).scan();

        assertThat(result.survivingFacts()).hasSize(2);
        assertThat(result.survivingFacts()).containsKey(1L);
        assertThat(result.survivingFacts()).containsKey(5L);
    }

    @Test
    void twoConcurrentCompactions_onDisjointPageSets_restoreShowsAllSurvivingFacts() throws Exception {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();

        // Pages 0+1: fact 1 survives, facts 2-4 die
        storage.insert(1L, "keep-a");
        storage.insert(2L, "drop"); storage.insert(3L, "drop"); storage.insert(4L, "drop");
        storage.safepoint(0);
        storage.retract(2L); storage.retract(3L); storage.retract(4L);
        storage.safepoint(1);

        // Pages 2+3: fact 5 survives, facts 6-8 die
        storage.insert(5L, "keep-b");
        storage.insert(6L, "drop"); storage.insert(7L, "drop"); storage.insert(8L, "drop");
        storage.safepoint(2);
        storage.retract(6L); storage.retract(7L); storage.retract(8L);
        storage.safepoint(3);

        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch go = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<?> compaction1 = pool.submit(() -> {
                ready.countDown();
                go.await();
                CompactionCoordinator.onDemand(storage).compact(Set.of("0", "1"));
                return null;
            });
            Future<?> compaction2 = pool.submit(() -> {
                ready.countDown();
                go.await();
                CompactionCoordinator.onDemand(storage).compact(Set.of("2", "3"));
                return null;
            });

            ready.await();
            go.countDown();

            compaction1.get();
            compaction2.get();
        } finally {
            pool.shutdown();
        }

        RestoreEngine.ScanResult result = new RestoreEngine(storage, new ModifyLambdaRegistry()).scan();

        assertThat(result.survivingFacts()).hasSize(2);
        assertThat(result.survivingFacts()).containsKey(1L);
        assertThat(result.survivingFacts()).containsKey(5L);
    }

    @Test
    void buildLivePageSet_noCompaction_returnsEmptyRetiredPages() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "a");
        storage.safepoint(0);
        storage.insert(2L, "b");
        storage.safepoint(1);

        assertThat(storage.livePageIds()).containsExactly("0", "1");
        assertThat(storage.retiredPageIds()).isEmpty();
    }

    @Test
    void buildLivePageSet_returnsRetiredSourcePages() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "a");
        storage.retract(1L);
        storage.safepoint(0);          // page "0": 0% live

        CompactionCoordinator.onDemand(storage).compact(Set.of("0"));

        
        assertThat(storage.retiredPageIds()).containsExactly("0");
    }

    @Test
    void buildLivePageSet_retireOnePage() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "a");
        storage.retract(1L);
        storage.safepoint(0);          // page "0": 0% live

        CompactionCoordinator.onDemand(storage).compact(Set.of("0"));

        assertThat(storage.retiredPageIds()).containsExactly("0");
    }

    @Test
    void buildLivePageSet_accumulatesRetiredPages() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();

        // Round 1: page "0" is sparse, compact and seal
        storage.insert(1L, "a");
        storage.retract(1L);
        storage.safepoint(0);
        CompactionCoordinator.onDemand(storage).compact(Set.of("0"));

        // Round 2: page "2" is sparse, compact and seal
        storage.insert(2L, "b");
        storage.retract(2L);
        storage.safepoint(1);
        CompactionCoordinator.onDemand(storage).compact(Set.of("1"));

        assertThat(storage.retiredPageIds()).containsExactlyInAnyOrder("0", "1");
    }
    
    // -------------------------------------------------------------------------
    // helpers
    // -------------------------------------------------------------------------

    private static List<JournalRecord> drainAll(final InMemoryJournalStorage storage) {
        List<JournalRecord> records = new ArrayList<>();
        try (JournalScanner scanner = storage.scan(0)) {
            scanner.forEachRemaining(records::add);
        }
        return records;
    }

    private static List<JournalRecord> recordsOfFact(final List<JournalRecord> records, final long factHandleId) {
        return records.stream()
                .filter(r -> (r instanceof InsertRecord ir && ir.factHandleId() == factHandleId)
                        || (r instanceof UpdateRecord ur && ur.factHandleId() == factHandleId)
                        || (r instanceof ModifyRecord mr && mr.factHandleId() == factHandleId)
                        || (r instanceof RetractRecord rr && rr.factHandleId() == factHandleId))
                .toList();
    }
}
