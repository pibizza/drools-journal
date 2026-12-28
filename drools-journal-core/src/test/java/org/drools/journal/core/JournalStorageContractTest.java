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
import org.drools.journal.api.JournalScanner;
import org.drools.journal.api.JournalStorage;
import org.drools.journal.api.Payload;
import org.drools.journal.api.RetractRecord;
import org.drools.journal.api.RuleMatchDeleteRecord;
import org.drools.journal.api.RuleMatchRecord;
import org.drools.journal.api.SafepointRecord;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Abstract contract test for {@link JournalStorage} implementations.
 *
 * <p>Extend this class and implement {@link #createStorage()} to verify that a
 * storage implementation honours the SPI contract. Chronicle and Aeron
 * implementations will extend this class in their own contract test subclasses.
 */
public abstract class JournalStorageContractTest {

    /** Returns a fresh, empty storage instance for each test. */
    protected abstract JournalStorage createStorage();

    /** Produces a simple {@link Payload} for use in semantic write tests. */
    protected Payload samplePayload() {
        return new EmbedStrategy().store("test-fact", null);
    }

    // -------------------------------------------------------------------------
    // latestPosition
    // -------------------------------------------------------------------------

    @Test
    void latestPosition_emptyJournal_returnsMinusOne() {
        try (JournalStorage storage = createStorage()) {
            assertThat(storage.latestPosition()).isEqualTo(-1L);
        }
    }

    @Test
    void latestPosition_afterWrite_returnsLastWrittenPosition() {
        try (JournalStorage storage = createStorage()) {
            storage.retract(0);
            long lastPos = storage.retract(1);
            assertThat(storage.latestPosition()).isEqualTo(lastPos);
        }
    }

    // -------------------------------------------------------------------------
    // write — position monotonicity
    // -------------------------------------------------------------------------

    @Test
    void write_returnsMonotonicallyIncreasingPositions() {
        try (JournalStorage storage = createStorage()) {
            long pos0 = storage.retract(0);
            long pos1 = storage.retract(1);
            long pos2 = storage.retract(2);
            assertThat(pos0).isLessThan(pos1);
            assertThat(pos1).isLessThan(pos2);
        }
    }

    // -------------------------------------------------------------------------
    // scan — coverage and content fidelity
    // -------------------------------------------------------------------------

    @Test
    void scan_emptyJournal_returnsEmptyScanner() {
        try (JournalStorage storage = createStorage();
             JournalScanner scanner = storage.scan(0)) {
            assertThat(scanner.hasNext()).isFalse();
        }
    }

    @Test
    void scan_fromZero_returnsAllRecordsWithCorrectContent() {
        try (JournalStorage storage = createStorage()) {
            storage.retract(0);
            storage.retract(1);
            storage.retract(2);
            storage.safepoint();

            try (JournalScanner scanner = storage.scan(0)) {
            	assertThat(scanner.next()).isEqualTo(new RetractRecord(0));
            	assertThat(scanner.next()).isEqualTo(new RetractRecord(1));
            	assertThat(scanner.next()).isEqualTo(new RetractRecord(2));
            	assertThat(scanner.next()).isInstanceOf(SafepointRecord.class);
            	assertThat(scanner.hasNext()).isFalse();
            }
        }
    }

    @Test
    void scan_multipleIndependentScannersOnSameStorage_doNotInterfere() {
        try (JournalStorage storage = createStorage()) {
            storage.retract(0);
            storage.safepoint();

            try (JournalScanner s1 = storage.scan(0);
                 JournalScanner s2 = storage.scan(0)) {
            	assertThat(s1.next()).isEqualTo(new RetractRecord(0));
            	assertThat(s1.next()).isInstanceOf(SafepointRecord.class);
            	assertThat(s1.hasNext()).isFalse();
            	assertThat(s2.next()).isEqualTo(new RetractRecord(0));
            	assertThat(s2.next()).isInstanceOf(SafepointRecord.class);
            	assertThat(s2.hasNext()).isFalse();
            }
        }
    }

    @Test
    void scannerCurrentPageId_stableWithinPage() {
        try (JournalStorage storage = createStorage()) {
            storage.insert(1L, samplePayload());
            storage.insert(2L, samplePayload());
            storage.safepoint();

            try (JournalScanner scanner = storage.scan(0)) {
                scanner.next();
                String pageId = scanner.currentPageId();
                assertThat(pageId).isNotNull();
                scanner.next(); // second insert, same page
                assertThat(scanner.currentPageId()).isEqualTo(pageId);
                scanner.next(); // safepoint, still same page
                assertThat(scanner.currentPageId()).isEqualTo(pageId);
            }
        }
    }

    @Test
    void scannerCurrentPageId_changesAfterSafepoint() {
        try (JournalStorage storage = createStorage()) {
            storage.insert(1L, samplePayload());
            storage.safepoint();
            storage.insert(2L, samplePayload());
            storage.safepoint();

            try (JournalScanner scanner = storage.scan(0)) {
                scanner.next(); // Insert(1) — page 0
                String page0Id = scanner.currentPageId();
                scanner.next(); // SafepointRecord — still page 0
                assertThat(scanner.currentPageId()).isEqualTo(page0Id);
                scanner.next(); // Insert(2) — page 1
                String page1Id = scanner.currentPageId();
                assertThat(page1Id).isNotEqualTo(page0Id);
                scanner.next(); // SafepointRecord — still page 1
                assertThat(scanner.currentPageId()).isEqualTo(page1Id);
            }
        }
    }

    // -------------------------------------------------------------------------
    // Unsealed pages (ADR-0005 rule 3, ADR-0006)
    // -------------------------------------------------------------------------

    @Test
    void scan_recordsAfterLastSafepoint_areNotReturned() {
        try (JournalStorage storage = createStorage()) {
            storage.insert(1L, samplePayload());
            storage.safepoint();                 // sealed page
            storage.insert(2L, samplePayload()); // open page — never sealed

            try (JournalScanner scanner = storage.scan(0)) {
                assertThat(((InsertRecord) scanner.next()).factHandleId()).isEqualTo(1L);
                assertThat(scanner.next()).isInstanceOf(SafepointRecord.class);
                assertThat(scanner.hasNext()).isFalse();
            }
        }
    }

    @Test
    void indexStatus_openPage_isNotLive() {
        try (JournalStorage storage = createStorage()) {
            storage.insert(1L, samplePayload());
            storage.safepoint();                 // sealed page
            storage.insert(2L, samplePayload()); // open page — never sealed

            assertThat(storage.indexStatus().livePageIds()).hasSize(1);
        }
    }

    @Test
    void discardUnsealed_onSameStorage_dropsUnsealedRecordsAndKeepsLaterWork() {
        try (JournalStorage storage = createStorage()) {
            storage.insert(1L, samplePayload());
            storage.safepoint();                 // sealed
            storage.insert(2L, samplePayload()); // unsealed
            storage.discardUnsealed();           // a new session starts on this same storage
            storage.insert(3L, samplePayload());
            storage.safepoint();                 // must seal fact 3 only, never fact 2

            try (JournalScanner scanner = storage.scan(0)) {
                assertThat(((InsertRecord) scanner.next()).factHandleId()).isEqualTo(1L);
                assertThat(scanner.next()).isInstanceOf(SafepointRecord.class);
                assertThat(((InsertRecord) scanner.next()).factHandleId()).isEqualTo(3L);
                assertThat(scanner.next()).isInstanceOf(SafepointRecord.class);
                assertThat(scanner.hasNext()).isFalse();
            }
        }
    }

    // -------------------------------------------------------------------------
    // close — idempotency
    // -------------------------------------------------------------------------

    @Test
    void storageClose_isIdempotent() {
        JournalStorage storage = createStorage();
        storage.close();
        storage.close();
    }

    @Test
    void scannerClose_isIdempotent() {
        try (JournalStorage storage = createStorage()) {
            storage.retract(0);
            JournalScanner scanner = storage.scan(0);
            scanner.close();
            scanner.close();
        }
    }

    // -------------------------------------------------------------------------
    // Semantic write API — insert / retract / ruleMatch / compaction
    // -------------------------------------------------------------------------

    @Test
    void insert_producesInsertRecordInScan() {
        try (JournalStorage storage = createStorage()) {
            Payload payload = samplePayload();
            storage.insert(42L, payload);
            storage.safepoint();

            try (JournalScanner scanner = storage.scan(0)) {
                InsertRecord record = (InsertRecord) scanner.next();
                assertThat(record.factHandleId()).isEqualTo(42L);
                assertThat(record.logical()).isFalse();
                assertThat(record.justifyingRuleMatchId()).isEqualTo(-1L);
                assertThat(record.payload()).isEqualTo(payload);
            }
        }
    }

    @Test
    void insertLogical_producesLogicalInsertRecordInScan() {
        try (JournalStorage storage = createStorage()) {
            Payload payload = samplePayload();
            storage.insertLogical(7L, payload, 99L);
            storage.safepoint();

            try (JournalScanner scanner = storage.scan(0)) {
                InsertRecord record = (InsertRecord) scanner.next();
                assertThat(record.factHandleId()).isEqualTo(7L);
                assertThat(record.logical()).isTrue();
                assertThat(record.justifyingRuleMatchId()).isEqualTo(99L);
            }
        }
    }

    @Test
    void retract_producesRetractRecordInScan() {
        try (JournalStorage storage = createStorage()) {
            storage.retract(55L);
            storage.safepoint();

            try (JournalScanner scanner = storage.scan(0)) {
                RetractRecord record = (RetractRecord) scanner.next();
                assertThat(record.factHandleId()).isEqualTo(55L);
            }
        }
    }

    @Test
    void ruleMatch_producesRuleMatchRecordInScan() {
        try (JournalStorage storage = createStorage()) {
            storage.ruleMatch(3L, "org.example", "myRule", new long[]{1L, 2L});
            storage.safepoint();
            try (JournalScanner scanner = storage.scan(0)) {
                RuleMatchRecord record = (RuleMatchRecord) scanner.next();
                assertThat(record.id()).isEqualTo(3L);
                assertThat(record.packageName()).isEqualTo("org.example");
                assertThat(record.ruleName()).isEqualTo("myRule");
                assertThat(record.factHandleIds()).containsExactly(1L, 2L);
                assertThat(record.justifiedFactHandleIds()).isEmpty();
            }
        }
    }

    @Test
    void ruleMatch_withJustifiedFacts_preservesJustifiedIdsInScan() {
        try (JournalStorage storage = createStorage()) {
            storage.ruleMatch(3L, "org.example", "myRule", new long[]{1L}, new long[]{7L, 8L});
            storage.safepoint();
            try (JournalScanner scanner = storage.scan(0)) {
                RuleMatchRecord record = (RuleMatchRecord) scanner.next();
                assertThat(record.factHandleIds()).containsExactly(1L);
                assertThat(record.justifiedFactHandleIds()).containsExactly(7L, 8L);
            }
        }
    }

    @Test
    void ruleMatchDelete_producesRuleMatchDeleteRecordInScan() {
        try (JournalStorage storage = createStorage()) {
            storage.ruleMatch(3L, "org.example", "myRule", new long[]{1L});
            storage.ruleMatchDelete(3L);
            storage.safepoint();
            try (JournalScanner scanner = storage.scan(0)) {
                assertThat(scanner.next()).isInstanceOf(RuleMatchRecord.class);
                assertThat(scanner.next()).isEqualTo(new RuleMatchDeleteRecord(3L));
            }
        }
    }
}
