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

import org.drools.journal.api.DurabilityMode;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class CompactionCoordinatorTest {

    @Test
    void twoArgConstructor_defaultsToJournalMode() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        assertThat(CompactionCoordinator.onDemand(storage).mode())
                .isEqualTo(DurabilityMode.JOURNAL);
    }

    @Test
    void threeArgConstructor_retainsGivenMode() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        CompactionCoordinator coordinator =
                new CompactionCoordinator(storage, Duration.ZERO, DurabilityMode.SNAPSHOT);
        assertThat(coordinator.mode()).isEqualTo(DurabilityMode.SNAPSHOT);
    }

    @Test
    void safepoint_whenAppended_rollsCurrentPage() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        assertThat(storage.currentPageNumber()).isEqualTo(0);
        storage.insert(1L, "a");
        storage.safepoint(0);
        assertThat(storage.currentPageNumber()).isEqualTo(1);
    }

    @Test
    void scan_emptyJournal_producesEmptyLivenessMap() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();

        Map<String, long[]> liveness = CompactionCoordinator.onDemand(storage).scanLiveness();

        assertThat(liveness).isEmpty();
    }

    @Test
    void page_withAllInsertsLive_isNotSparse() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "a");
        storage.safepoint(0);

        Map<String, long[]> liveness = CompactionCoordinator.onDemand(storage).scanLiveness();

        assertThat(CompactionCoordinator.isSparse(liveness.get("0"))).isFalse();
    }

    @Test
    void page_withAllInsertsRetracted_isSparse() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "a");
        storage.retract(1L);
        storage.safepoint(0);

        Map<String, long[]> liveness = CompactionCoordinator.onDemand(storage).scanLiveness();

        assertThat(CompactionCoordinator.isSparse(liveness.get("0"))).isTrue();
    }

    @Test
    void page_withOnlyMatchDelete_isSparse() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "a");
        storage.ruleMatch(1L, "org.example", "MyRule", new long[]{1L});
        storage.safepoint(0);
        storage.ruleMatchDelete(1L);
        storage.safepoint(1);       // page "1": [ruleMatchDelete(1)] — pure overhead

        Map<String, long[]> liveness = CompactionCoordinator.onDemand(storage).scanLiveness();

        assertThat(liveness.get("1")).containsExactly(0L, 1L);
        assertThat(CompactionCoordinator.isSparse(liveness.get("1"))).isTrue();
    }

    @Test
    void insertAndRetract_inSamePage_liveCountIsZero() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "a");
        storage.retract(1L);
        storage.safepoint(0);        // page "0": [insert(1), retract(1)]

        Map<String, long[]> liveness = CompactionCoordinator.onDemand(storage).scanLiveness();

        assertThat(liveness.get("0")[0]).isEqualTo(0L); // liveCount
    }

    @Test
    void retract_onLaterPageThanInsert_countedInRetractPageTotal() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "a");
        storage.safepoint(0);        // page "0": [insert(1)]
        storage.retract(1L);
        storage.safepoint(1);        // page "1": [retract(1)]

        Map<String, long[]> liveness = CompactionCoordinator.onDemand(storage).scanLiveness();

        assertThat(liveness.get("1")[1]).isEqualTo(1L); // totalCount — retract occupies space
    }

    @Test
    void retract_onLaterPageThanInsert_decrementsLiveCountOnInsertPage() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "a");
        storage.safepoint(0);        // page "0": [insert(1)]
        storage.retract(1L);
        storage.safepoint(1);        // page "1": [retract(1)]

        Map<String, long[]> liveness = CompactionCoordinator.onDemand(storage).scanLiveness();

        assertThat(liveness.get("0")[0]).isEqualTo(0L); // insert is no longer live
    }

    @Test
    void modifyRecord_forLiveFact_countsAsLive() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "a");
        storage.modify(1L, "Rule_MyRule_modify_0", new byte[0]);
        storage.safepoint(0);

        Map<String, long[]> liveness = CompactionCoordinator.onDemand(storage).scanLiveness();

        long[] counts = liveness.get("0");
        // A modify is the current state of a live fact, so it counts as live content —
        // otherwise a page holding live-fact deltas scores as sparse and gets merged away.
        assertThat(counts[0]).isEqualTo(2L); // liveCount — insert + modify both live
        assertThat(counts[1]).isEqualTo(2L); // totalCount — both records occupy space
    }

    @Test
    void retract_onLaterPageThanModify_decrementsLiveCountOnModifyPage() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "a");
        storage.safepoint(0);        // page "0": [insert(1)]
        storage.modify(1L, "Rule_MyRule_modify_0", new byte[0]);
        storage.safepoint(1);        // page "1": [modify(1)]
        storage.retract(1L);
        storage.safepoint(2);        // page "2": [retract(1)]

        Map<String, long[]> liveness = CompactionCoordinator.onDemand(storage).scanLiveness();

        // Retract reverses the fact's live contribution on every page it touched —
        // the modify page becomes dead weight, not just the insert page.
        assertThat(liveness.get("0")[0]).isEqualTo(0L); // insert no longer live
        assertThat(liveness.get("1")[0]).isEqualTo(0L); // modify no longer live
    }

    @Test
    void ruleMatchRecord_inLivenessTracking_countsInTotalOnly() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "a");
        storage.ruleMatch(1L, "myRule", 1L);
        storage.safepoint(0);

        Map<String, long[]> liveness = CompactionCoordinator.onDemand(storage).scanLiveness();

        long[] counts = liveness.get("0");
        assertThat(counts[0]).isEqualTo(1L); // liveCount — ruleMatch does not contribute
        assertThat(counts[1]).isEqualTo(2L); // totalCount — ruleMatch is counted
    }

    @Test
    void inserts_acrossTwoPages_trackedSeparately() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "a");
        storage.safepoint(0);        // page "0": [insert(1)]
        storage.insert(2L, "b");
        storage.safepoint(1);        // page "1": [insert(2)]

        Map<String, long[]> liveness = CompactionCoordinator.onDemand(storage).scanLiveness();

        assertThat(liveness.get("0")[0]).isEqualTo(1L); // liveCount
        assertThat(liveness.get("1")[0]).isEqualTo(1L); // liveCount
    }

    @Test
    void singlePage_singleInsert_isLive() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "a");
        storage.safepoint(0);

        Map<String, long[]> liveness = CompactionCoordinator.onDemand(storage).scanLiveness();

        long[] counts = liveness.get("0");
        assertThat(counts[0]).isEqualTo(1L); // liveCount
        assertThat(counts[1]).isEqualTo(1L); // totalCount
    }

    @Test
    void durationZero_start_doesNotCreateCompactorThread() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        CompactionCoordinator coordinator = new CompactionCoordinator(storage, Duration.ZERO);

        coordinator.start();

        boolean compactorThreadAlive = Thread.getAllStackTraces().keySet().stream()
                .anyMatch(t -> "drools-journal-compactor".equals(t.getName()));
        assertThat(compactorThreadAlive).isFalse();
    }

    @Test
    void scanLiveness_reinsertSameFactOnLaterPage_decrementsOldPageLiveCount() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "original");
        storage.safepoint(0);              // page "0": [insert(1)]
        storage.insert(1L, "updated");
        storage.safepoint(1);              // page "1": [insert(1)] — supersedes page "0"

        Map<String, long[]> liveness = CompactionCoordinator.onDemand(storage).scanLiveness();

        assertThat(liveness.get("0")[0]).isEqualTo(0L); // old insert is dead
        assertThat(liveness.get("1")[0]).isEqualTo(1L); // new insert is live
    }

    @Test
    void retirePages_inMemory_removesSourcePagesFromJournal() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "a");
        storage.safepoint(0);           // page "0"
        storage.insert(2L, "b");
        storage.safepoint(1);           // page "1"

        assertThat(storage.currentPageNumber()).isEqualTo(2);

        storage.retirePages("0");

        assertThat(storage.currentPageNumber()).isEqualTo(1);
    }

    @Test
    void runRetirementCycle_retiresSourcePages() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "a");
        storage.retract(1L);
        storage.safepoint(0);           // page "0": 0% live

        CompactionCoordinator.onDemand(storage).compact(Set.of("0"));

        int pageCountBefore = storage.currentPageNumber();

        CompactionCoordinator.onDemand(storage).runRetirementCycle();

        assertThat(storage.currentPageNumber()).isLessThan(pageCountBefore);
    }

    @Test
    void runRetirementCycle_calledTwiceAfterCompaction_isIdempotent() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "a");
        storage.retract(1L);
        storage.safepoint(0);           // page "0": 0% live

        CompactionCoordinator.onDemand(storage).compact(Set.of("0"));

        CompactionCoordinator coordinator = CompactionCoordinator.onDemand(storage);

        int pageCountBefore = storage.currentPageNumber();
        
        coordinator.runRetirementCycle();   // first cycle: physically retires page "0" from the journal

        assertThat(storage.currentPageNumber()).isEqualTo(pageCountBefore - 1);
        
        coordinator.runRetirementCycle();  // second cycle
        
        assertThat(storage.currentPageNumber()).isEqualTo(pageCountBefore - 1);
    }

    @Test
    void retirePages_inMemory_unknownPageId_isIgnored() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "a");
        storage.safepoint(0);

        storage.retirePages("nonexistent");

        assertThat(storage.currentPageNumber()).isEqualTo(1);
    }

    @Test
    void stop_whenNeverStarted_isNoOp() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        CompactionCoordinator coordinator = new CompactionCoordinator(storage, Duration.ZERO);

        coordinator.stop(); // must not throw
    }

    @Test
    void scanLiveness_excludesRetiredPages() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "a");
        storage.insert(2L, "b");
        storage.insert(3L, "c");
        storage.insert(4L, "d");
        storage.safepoint(0);            // page "0": 4 inserts
        storage.retract(2L);
        storage.retract(3L);
        storage.retract(4L);
        storage.safepoint(1);            // page "1": 3 retracts

        CompactionCoordinator.onDemand(storage).compact(Set.of("0", "1"));

        Map<String, long[]> liveness = CompactionCoordinator.onDemand(storage).scanLiveness();

        assertThat(liveness).doesNotContainKey("0");
        assertThat(liveness).doesNotContainKey("1");
    }

    @Test
    void scanLiveness_includesMergedPage() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "a");
        storage.insert(2L, "b");
        storage.insert(3L, "c");
        storage.insert(4L, "d");
        storage.safepoint(0);
        storage.retract(2L);
        storage.retract(3L);
        storage.retract(4L);
        storage.safepoint(1);

        CompactionCoordinator.onDemand(storage).compact(Set.of("0", "1"));

        Map<String, long[]> liveness = CompactionCoordinator.onDemand(storage).scanLiveness();

        // The merged page should be present and contain the one surviving fact
        assertThat(liveness).hasSize(1);
        String mergedPageId = liveness.keySet().iterator().next();
        assertThat(mergedPageId).startsWith("m-");
        assertThat(liveness.get(mergedPageId)[0]).isEqualTo(1L);
    }

    @Test
    void scanLiveness_twoSequentialCompactions_excludesAllRetiredPages() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();

        // Round 1: pages "0" and "1" compacted, fact 1 survives
        storage.insert(1L, "keep");
        storage.insert(2L, "drop");
        storage.insert(3L, "drop");
        storage.insert(4L, "drop");
        storage.safepoint(0);
        storage.retract(2L);
        storage.retract(3L);
        storage.retract(4L);
        storage.safepoint(1);
        CompactionCoordinator.onDemand(storage).compact(Set.of("0", "1"));

        // Round 2: pages "2" and "3" compacted, fact 5 survives.
        // Page ids come from the storage's page counter (0,1,2,3,...), which is
        // independent of the safepoint sequence numbers passed below.
        storage.insert(5L, "keep");
        storage.insert(6L, "drop");
        storage.insert(7L, "drop");
        storage.insert(8L, "drop");
        storage.safepoint(3);
        storage.retract(6L);
        storage.retract(7L);
        storage.retract(8L);
        storage.safepoint(4);
        CompactionCoordinator.onDemand(storage).compact(Set.of("2", "3"));

        Map<String, long[]> liveness = CompactionCoordinator.onDemand(storage).scanLiveness();

        assertThat(liveness).doesNotContainKey("0");
        assertThat(liveness).doesNotContainKey("1");
        assertThat(liveness).doesNotContainKey("2");
        assertThat(liveness).doesNotContainKey("3");
        // Only the two merged pages should remain
        assertThat(liveness).hasSize(2);
        assertThat(liveness.keySet()).allSatisfy(id -> assertThat(id).startsWith("m-"));
    }

    @Test
    void runMergingCycle_snapshotMode_mergesAllSealedPagesIntoOne() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "a");
        storage.safepoint(0);            // page "0": [insert(1)] — all live, not sparse
        storage.insert(2L, "b");
        storage.safepoint(1);            // page "1": [insert(2)] — all live, not sparse
        storage.insert(3L, "c");
        storage.safepoint(2);            // page "2": [insert(3)] — all live, not sparse

        CompactionCoordinator coordinator =
                new CompactionCoordinator(storage, Duration.ZERO, DurabilityMode.SNAPSHOT);
        coordinator.runMergingCycle();

        Map<String, long[]> liveness = coordinator.scanLiveness();

        // SNAPSHOT merges every sealed live page regardless of sparsity — unlike JOURNAL,
        // which would leave these three non-sparse pages untouched.
        assertThat(liveness).hasSize(1);
        String mergedPageId = liveness.keySet().iterator().next();
        assertThat(mergedPageId).startsWith("m-");
        assertThat(liveness.get(mergedPageId)[0]).isEqualTo(3L); // all three facts survive
    }

    @Test
    void runMergingCycle_snapshotMode_singleSealedPage_isNoOp() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "a");
        storage.safepoint(0);            // page "0" — the only sealed page

        CompactionCoordinator coordinator =
                new CompactionCoordinator(storage, Duration.ZERO, DurabilityMode.SNAPSHOT);
        coordinator.runMergingCycle();

        Map<String, long[]> liveness = coordinator.scanLiveness();

        // Nothing to merge — the single page is left as-is, no "m-" page created.
        assertThat(liveness).containsOnlyKeys("0");
    }

    @Test
    void runMergingCycle_snapshotModeTwice_retiresFirstMergedPage() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "a");
        storage.safepoint(0);            // page "0"
        storage.insert(2L, "b");
        storage.safepoint(1);            // page "1"

        CompactionCoordinator coordinator =
                new CompactionCoordinator(storage, Duration.ZERO, DurabilityMode.SNAPSHOT);
        coordinator.runMergingCycle();   // cycle 1: "0" + "1" -> m1

        assertThat(storage.livePageIds()).hasSize(1);
        String firstMergedPageId = storage.livePageIds().get(0);

        storage.insert(3L, "c");
        storage.safepoint(2);            // page "2"

        coordinator.runMergingCycle();   // cycle 2: m1 + "2" -> m2

        // m2 already holds m1's facts, so m1 must be retired. If it stayed live,
        // restore would replay facts 1 and 2 twice (once from m1, once from m2).
        assertThat(storage.retiredPageIds()).contains(firstMergedPageId);
        assertThat(storage.livePageIds()).hasSize(1);
        String secondMergedPageId = storage.livePageIds().get(0);
        assertThat(secondMergedPageId).startsWith("m-").isNotEqualTo(firstMergedPageId);
        assertThat(coordinator.scanLiveness().get(secondMergedPageId)[0]).isEqualTo(3L);
    }

    @Test
    void runMergingCycle_journalMode_leavesNonSparsePagesUntouched() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "a");
        storage.safepoint(0);
        storage.insert(2L, "b");
        storage.safepoint(1);

        CompactionCoordinator coordinator =
                new CompactionCoordinator(storage, Duration.ZERO, DurabilityMode.JOURNAL);
        coordinator.runMergingCycle();

        Map<String, long[]> liveness = coordinator.scanLiveness();

        // JOURNAL only merges sparse runs — these two full pages are untouched.
        assertThat(liveness).containsOnlyKeys("0", "1");
    }

    @Test
    void scanLiveness_sourcePagesSurvive() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, "a");
        storage.insert(2L, "b");
        storage.safepoint(0);
        storage.retract(2L);
        storage.safepoint(1);

        CompactionCoordinator.onDemand(storage).compact(Set.of("0", "1"));

        Map<String, long[]> liveness = CompactionCoordinator.onDemand(storage).scanLiveness();

        assertThat(liveness).hasSize(1);
        assertThat(liveness.keySet()).allSatisfy(id -> assertThat(id).startsWith("m-"));
    }
}
