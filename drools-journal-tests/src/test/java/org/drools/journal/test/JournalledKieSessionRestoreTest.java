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
package org.drools.journal.test;

import java.time.Duration;

import java.util.Collection;
import java.util.Set;

import org.drools.journal.api.DurabilityMode;
import org.drools.journal.api.DurableSessionOption;
import org.drools.journal.api.JournalStorage;
import org.drools.journal.core.CompactionCoordinator;
import org.drools.journal.core.InMemoryJournalStorage;
import org.drools.journal.core.EmbedStrategy;
import org.drools.journal.core.JournalledKieSession;
import org.junit.jupiter.api.Test;
import org.kie.api.KieBase;
import org.kie.api.KieServices;
import org.kie.api.io.ResourceType;
import org.kie.api.runtime.Environment;
import org.kie.api.runtime.KieSession;
import org.kie.api.runtime.rule.FactHandle;
import org.kie.internal.utils.KieHelper;

import static org.assertj.core.api.Assertions.assertThat;

class JournalledKieSessionRestoreTest {

    private static final String RULE = """
            package org.drools.journal.test
            rule "ProcessFact"
            when
                $i: Integer()
            then
            end
            """;

    private static final String LOGICAL_RULE = """
            package org.drools.journal.test
            rule "LogicalInserter"
            when
                $i: Integer()
            then
                drools.insertLogical("hello");
            end
            """;

    private static final String ADULT_RULE = """
            package org.drools.journal.test
            import org.drools.journal.test.Person
            rule "Adult"
            when
                $p: Person(age >= 18)
            then
                drools.insertLogical("adult present");
            end
            """;

    private static final String PLAIN_INSERT_RULE = """
            package org.drools.journal.test
            rule "PlainInserter"
            when
                $i: Integer()
            then
                insert("plain");
            end
            """;

    private static final String PLAIN_ADULT_RULE = """
            package org.drools.journal.test
            import org.drools.journal.test.Person
            rule "Adult"
            when
                $p: Person(age >= 18)
            then
            end
            """;

    private static Environment journalEnv(final JournalStorage storage) {
        Environment env = KieServices.get().newEnvironment();
        env.set(DurableSessionOption.PROPERTY_NAME, DurableSessionOption.newSession()
                .withJournalStorage(storage)
                .withCompactionInterval(Duration.ZERO));
        return env;
    }

    private static Environment snapshotEnv(final JournalStorage storage) {
        Environment env = KieServices.get().newEnvironment();
        env.set(DurableSessionOption.PROPERTY_NAME, DurableSessionOption.newSession()
                .withJournalStorage(storage)
                .withMode(DurabilityMode.SNAPSHOT)
                .withCompactionInterval(Duration.ZERO));
        return env;
    }

    @Test
    void open_fromEmptyStorage_sessionIsEmpty() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();

        try (KieSession session = new KieHelper().addContent(RULE, ResourceType.DRL)
                .build().newKieSession(null, journalEnv(storage))) {
            assertThat(session.getObjects()).isEmpty();
        }
    }

    @Test
    void open_fromJournalWithSurvivingFact_factIsInWorkingMemory() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, new EmbedStrategy().store(42, null));
        storage.safepoint();

        try (KieSession session = new KieHelper().addContent(RULE, ResourceType.DRL)
                .build().newKieSession(null, journalEnv(storage))) {
            assertThat(session.getObjects()).singleElement().isEqualTo(42);
        }
    }

    @Test
    void open_fromJournalWithAlreadyFiredRule_ruleDoesNotFireAgain() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, new EmbedStrategy().store(42, null));
        storage.ruleMatch(1L, "org.drools.journal.test", "ProcessFact", new long[]{1L});
        storage.safepoint();

        try (KieSession session = new KieHelper().addContent(RULE, ResourceType.DRL)
                .build().newKieSession(null, journalEnv(storage))) {
            assertThat(session.fireAllRules()).isZero();
        }
    }

    @Test
    void open_fromJournalWithRetractedFact_sessionIsEmpty() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, new EmbedStrategy().store(42, null));
        storage.retract(1L);
        storage.safepoint();

        try (KieSession session = new KieHelper().addContent(RULE, ResourceType.DRL)
                .build().newKieSession(null, journalEnv(storage))) {
            assertThat(session.getObjects()).isEmpty();
        }
    }

    // -------------------------------------------------------------------------
    // End-to-end restore: Session 1 runs → Session 2 restores from same storage
    // -------------------------------------------------------------------------

    @Test
    void endToEnd_insertAndFire_restoredSessionHasFactAndRuleDoesNotFireAgain() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        KieBase kbase = new KieHelper().addContent(RULE, ResourceType.DRL).build();

        try (KieSession session1 = kbase.newKieSession(null, journalEnv(storage))) {
            session1.insert(42);
            session1.fireAllRules();
        }

        try (KieSession session2 = kbase.newKieSession(null, journalEnv(storage))) {
            assertThat(session2.getObjects()).singleElement().isEqualTo(42);
            assertThat(session2.fireAllRules()).isZero();
        }
    }

    @Test
    void endToEnd_insertRetractFire_restoredSessionIsEmpty() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        KieBase kbase = new KieHelper().addContent(RULE, ResourceType.DRL).build();

        try (KieSession session1 = kbase.newKieSession(null, journalEnv(storage))) {
            FactHandle handle = session1.insert(42);
            session1.delete(handle);
            session1.fireAllRules();
        }

        try (KieSession session2 = kbase.newKieSession(null, journalEnv(storage))) {
            assertThat(session2.getObjects()).isEmpty();
            assertThat(session2.fireAllRules()).isZero();
        }
    }

    @Test
    void endToEnd_multipleSessions_eachResumesCorrectly() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        KieBase kbase = new KieHelper().addContent(RULE, ResourceType.DRL).build();

        try (KieSession session1 = kbase.newKieSession(null, journalEnv(storage))) {
            session1.insert(1);
            session1.fireAllRules();
        }

        try (KieSession session2 = kbase.newKieSession(null, journalEnv(storage))) {
            assertThat(session2.getObjects()).singleElement().isEqualTo(1);
            session2.insert(2);
            session2.fireAllRules();
        }

        try (KieSession session3 = kbase.newKieSession(null, journalEnv(storage))) {
            @SuppressWarnings("unchecked")
            java.util.Collection<Object> objects3 = (java.util.Collection<Object>) session3.getObjects();
            assertThat(objects3).containsExactlyInAnyOrder(1, 2);
            assertThat(session3.fireAllRules()).isZero();
        }
    }

    @Test
    void restart_insertWithoutFire_isNeverRestoredNorSealedLater() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        KieBase kbase = new KieHelper().addContent(RULE, ResourceType.DRL).build();

        try (KieSession session1 = kbase.newKieSession(null, journalEnv(storage))) {
            session1.insert(1);
            session1.fireAllRules();   // sealed
            session1.insert(2);        // unsealed: no fireAllRules() before the restart
        }

        // ADR-0006: an unsealed page is never restored...
        try (KieSession session2 = kbase.newKieSession(null, journalEnv(storage))) {
            assertThat(session2.getObjects()).singleElement().isEqualTo(1);
            // ...and a later safepoint must never seal it. No new insert here: a new fact
            // would reuse the unsealed insert's handle id and hide the leak on restore.
            session2.fireAllRules();
        }

        try (KieSession session3 = kbase.newKieSession(null, journalEnv(storage))) {
            assertThat(session3.getObjects()).singleElement().isEqualTo(1);
        }
    }

    @Test
    void endToEnd_firedRuleSurvivesCompaction_restoredSessionDoesNotRefire() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        KieBase kbase = new KieHelper().addContent(RULE, ResourceType.DRL).build();

        try (KieSession session1 = kbase.newKieSession(null, journalEnv(storage))) {
            session1.insert(42);
            session1.fireAllRules();   // page "0": insert(42) + RuleMatchRecord(ProcessFact,[42])
        }

        // Force-merge the sealed page. With the #72 fix the fired match survives the merge, so
        // the restored already-fired set still suppresses it.
        CompactionCoordinator.onDemand(storage).compact(Set.of("0"));

        try (KieSession session2 = kbase.newKieSession(null, journalEnv(storage))) {
            assertThat(session2.getObjects()).singleElement().isEqualTo(42);
            assertThat(session2.fireAllRules()).isZero(); // must not re-fire
        }
    }

    @Test
    void compactNow_snapshotModeSeveralSealedPages_restoresLiveFactsFromSingleMergedPage() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        KieBase kbase = new KieHelper().addContent(RULE, ResourceType.DRL).build();

        try (KieSession session1 = kbase.newKieSession(null, snapshotEnv(storage))) {
            session1.insert(1);
            session1.fireAllRules();                 // page "0": insert(1) + match
            FactHandle handle2 = session1.insert(2);
            session1.fireAllRules();                 // page "1": insert(2) + match
            session1.insert(3);
            session1.fireAllRules();                 // page "2": insert(3) + match
            session1.delete(handle2);
            session1.fireAllRules();                 // page "3": retract(2)

            // SNAPSHOT policy: merge every sealed page, regardless of sparsity.
            ((JournalledKieSession) session1).compactNow();
        }

        // All sealed pages collapsed into a single merged snapshot page.
        assertThat(storage.indexStatus().livePageIds()).singleElement()
                .satisfies(id -> assertThat(id).startsWith("m-"));

        // Restore deliberately uses JOURNAL mode: the snapshot is an ordinary merged page.
        // SNAPSHOT-specific restore behaviour is #65.
        try (KieSession session2 = kbase.newKieSession(null, journalEnv(storage))) {
            @SuppressWarnings("unchecked")
            Collection<Object> objects = (Collection<Object>) session2.getObjects();
            assertThat(objects).containsExactlyInAnyOrder(1, 3);   // retracted fact 2 dropped
            assertThat(session2.fireAllRules()).isZero();          // live matches carried → no re-fire
        }
    }

    @Test
    void endToEnd_logicalFactLosesSupportThenCompacted_restoresEmpty() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        KieBase kbase = new KieHelper().addContent(LOGICAL_RULE, ResourceType.DRL).build();

        try (KieSession session1 = kbase.newKieSession(null, journalEnv(storage))) {
            FactHandle handle = session1.insert(42);
            session1.fireAllRules();   // page "0": insert(42) + match + insertLogical("hello")
            session1.delete(handle);
            session1.fireAllRules();   // page "1": retract(42) + TMS retract("hello")
        }

        // Retracting the non-logical support cascaded (via TMS) into retracting the logical
        // fact; both pages are now fully dead and get merged away. Restore must be empty.
        CompactionCoordinator.onDemand(storage).compact(Set.of("0", "1"));

        try (KieSession session2 = kbase.newKieSession(null, journalEnv(storage))) {
            assertThat(session2.getObjects()).isEmpty();
            assertThat(session2.fireAllRules()).isZero();
        }
    }

    @Test
    void open_fromJournalWithLogicalFact_retractingSupportRemovesLogicalFact() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        storage.insert(1L, new EmbedStrategy().store(42, null));
        storage.ruleMatch(1L, "org.drools.journal.test", "LogicalInserter", new long[]{1L});
        storage.insertLogical(2L, new EmbedStrategy().store("hello", null), 1L);
        storage.safepoint();

        try (KieSession session = new KieHelper().addContent(LOGICAL_RULE, ResourceType.DRL)
                .build().newKieSession(null, journalEnv(storage))) {
            Object integer = session.getObjects(o -> o instanceof Integer).iterator().next();
            session.delete(session.getFactHandle(integer));
            session.fireAllRules();
            assertThat(session.getObjects()).isEmpty();
        }
    }

    @Test
    void endToEnd_plainInsertFromRuleThenRestore_deletingTriggerKeepsInsertedFact() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        KieBase kbase = new KieHelper().addContent(PLAIN_INSERT_RULE, ResourceType.DRL).build();

        try (KieSession session1 = kbase.newKieSession(null, journalEnv(storage))) {
            session1.insert(42);
            session1.fireAllRules();   // rule inserts "plain" as a stated (non-logical) fact
        }

        try (KieSession session2 = kbase.newKieSession(null, journalEnv(storage))) {
            Object integer = session2.getObjects(o -> o instanceof Integer).iterator().next();
            session2.delete(session2.getFactHandle(integer));
            session2.fireAllRules();
            // A stated fact does not depend on the match that inserted it.
            assertThat(session2.getObjects()).singleElement().isEqualTo("plain");
        }
    }

    @Test
    void endToEnd_twoJustificationsThenRestore_killingOneKeepsLogicalFact() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        KieBase kbase = new KieHelper().addContent(ADULT_RULE, ResourceType.DRL).build();

        try (KieSession session1 = kbase.newKieSession(null, journalEnv(storage))) {
            session1.insert(new Person("A1", 20));
            session1.insert(new Person("A2", 30));
            session1.fireAllRules();   // "adult present" justified by both matches
        }

        try (KieSession session2 = kbase.newKieSession(null, journalEnv(storage))) {
            Person a1 = personNamed(session2, "A1");
            a1.setAge(10);
            session2.update(session2.getFactHandle(a1), a1);
            session2.fireAllRules();
            // A2 still justifies the logical fact.
            assertThat(session2.getObjects(o -> o instanceof String)).singleElement().isEqualTo("adult present");
        }
    }

    @Test
    void endToEnd_firstJustificationDiesThenRestore_logicalFactRestoredFromTheSecond() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        KieBase kbase = new KieHelper().addContent(ADULT_RULE, ResourceType.DRL).build();

        try (KieSession session1 = kbase.newKieSession(null, journalEnv(storage))) {
            Person a1 = new Person("A1", 20);
            FactHandle handle1 = session1.insert(a1);
            session1.insert(new Person("A2", 30));
            session1.fireAllRules();
            a1.setAge(10);
            session1.update(handle1, a1);
            session1.fireAllRules();   // first justification gone, A2 still justifies the fact
        }

        try (KieSession session2 = kbase.newKieSession(null, journalEnv(storage))) {
            assertThat(session2.getObjects(o -> o instanceof String)).singleElement().isEqualTo("adult present");
            assertThat(session2.fireAllRules()).isZero();

            Person a2 = personNamed(session2, "A2");
            a2.setAge(10);
            session2.update(session2.getFactHandle(a2), a2);
            session2.fireAllRules();
            // The restored justification is live TMS wiring: losing it retracts the fact.
            assertThat(session2.getObjects(o -> o instanceof String)).isEmpty();
        }
    }

    private static Person personNamed(final KieSession session, final String name) {
        return (Person) session.getObjects(o -> o instanceof Person p && p.getName().equals(name))
                .iterator().next();
    }

    // -------------------------------------------------------------------------
    // Restored matches keep their lifecycle after the restart
    // -------------------------------------------------------------------------

    private static Person onlyPerson(final KieSession session) {
        return (Person) session.getObjects(o -> o instanceof Person).iterator().next();
    }

    private static void firedAdultBeforeRestart(final KieBase kbase, final InMemoryJournalStorage storage) {
        try (KieSession session1 = kbase.newKieSession(null, journalEnv(storage))) {
            session1.insert(new Person("A", 20));
            session1.fireAllRules();
        }
    }

    // Invariant I3: one id, one fact across restarts. The survivor B sits behind a retracted
    // fact, so a restore that hands it a fresh handle id may give it A's old id.
    @Test
    void retractAfterRestore_survivorBehindRetractedFact_staysRetractedOnNextRestore() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        KieBase kbase = new KieHelper().addContent(PLAIN_ADULT_RULE, ResourceType.DRL).build();

        try (KieSession session1 = kbase.newKieSession(null, journalEnv(storage))) {
            FactHandle a = session1.insert(new Person("A", 10));
            session1.insert(new Person("B", 10));
            session1.delete(a);
            session1.fireAllRules();
        }

        try (KieSession session2 = kbase.newKieSession(null, journalEnv(storage))) {
            Person b = onlyPerson(session2);
            session2.delete(session2.getFactHandle(b));
            session2.fireAllRules();
        }

        assertThat(storage).hasToString("""
                INSERT  id=1  Person(A:10)
                INSERT  id=2  Person(B:10)
                RETRACT  id=1
                SAFEPOINT  seq=0
                RETRACT  id=2
                SAFEPOINT  seq=1
                """);
        try (KieSession session3 = kbase.newKieSession(null, journalEnv(storage))) {
            assertThat(session3.getObjects(o -> o instanceof Person)).isEmpty();
        }
    }

    @Test
    void endToEnd_restoreThenModifyKeepingMatch_ruleFiresAgainAndSupersedesRestoredMatch() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        KieBase kbase = new KieHelper().addContent(PLAIN_ADULT_RULE, ResourceType.DRL).build();
        firedAdultBeforeRestart(kbase, storage);

        try (KieSession session2 = kbase.newKieSession(null, journalEnv(storage))) {
            Person a = onlyPerson(session2);
            a.setAge(25);
            session2.update(session2.getFactHandle(a), a);
            assertThat(session2.fireAllRules()).isEqualTo(1);
        }

        assertThat(storage).hasToString("""
                INSERT  id=1  Person(A:20)
                MATCH  id=1  pkg=org.drools.journal.test  rule=Adult  facts=[1]
                SAFEPOINT  seq=0
                UPDATE  id=1  Person(A:25)
                MATCH-DELETE  id=1
                MATCH  id=2  pkg=org.drools.journal.test  rule=Adult  facts=[1]
                SAFEPOINT  seq=1
                """);
    }

    @Test
    void endToEnd_restoreThenMatchDiesAndReforms_journalsDeleteAndRuleFiresAgain() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        KieBase kbase = new KieHelper().addContent(PLAIN_ADULT_RULE, ResourceType.DRL).build();
        firedAdultBeforeRestart(kbase, storage);

        try (KieSession session2 = kbase.newKieSession(null, journalEnv(storage))) {
            Person a = onlyPerson(session2);
            FactHandle handle = session2.getFactHandle(a);
            a.setAge(15);
            session2.update(handle, a);
            assertThat(session2.fireAllRules()).isZero();
            a.setAge(25);
            session2.update(handle, a);
            assertThat(session2.fireAllRules()).isEqualTo(1);
        }

        assertThat(storage).hasToString("""
                INSERT  id=1  Person(A:20)
                MATCH  id=1  pkg=org.drools.journal.test  rule=Adult  facts=[1]
                SAFEPOINT  seq=0
                UPDATE  id=1  Person(A:15)
                MATCH-DELETE  id=1
                SAFEPOINT  seq=1
                UPDATE  id=1  Person(A:25)
                MATCH  id=2  pkg=org.drools.journal.test  rule=Adult  facts=[1]
                SAFEPOINT  seq=2
                """);
    }

    @Test
    void endToEnd_restartThenNewFiring_matchIdContinuesAfterJournaledOnes() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        KieBase kbase = new KieHelper().addContent(PLAIN_ADULT_RULE, ResourceType.DRL).build();
        firedAdultBeforeRestart(kbase, storage);

        try (KieSession session2 = kbase.newKieSession(null, journalEnv(storage))) {
            session2.insert(new Person("B", 30));
            session2.fireAllRules();
        }

        assertThat(storage).hasToString("""
                INSERT  id=1  Person(A:20)
                MATCH  id=1  pkg=org.drools.journal.test  rule=Adult  facts=[1]
                SAFEPOINT  seq=0
                INSERT  id=2  Person(B:30)
                MATCH  id=2  pkg=org.drools.journal.test  rule=Adult  facts=[2]
                SAFEPOINT  seq=1
                """);
    }

    private static final String CHAINED_ON_LOGICAL_RULES = """
            package org.drools.journal.test
            import org.drools.journal.test.Person
            rule "Adult"
            when
                $p: Person(age >= 18)
            then
                drools.insertLogical("adult present");
            end

            rule "Greet"
            when
                String(this == "adult present")
            then
            end
            """;

    @Test
    void endToEnd_ruleMatchingALogicalFactFiredThenRestore_doesNotFireAgain() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        KieBase kbase = new KieHelper().addContent(CHAINED_ON_LOGICAL_RULES, ResourceType.DRL).build();

        try (KieSession session1 = kbase.newKieSession(null, journalEnv(storage))) {
            session1.insert(new Person("A", 20));
            assertThat(session1.fireAllRules()).isEqualTo(2);
        }

        try (KieSession session2 = kbase.newKieSession(null, journalEnv(storage))) {
            assertThat(session2.getObjects()).hasSize(2);
            assertThat(session2.fireAllRules()).isZero();
        }
    }

    private static final String TWO_LEVEL_LOGICAL_CHAIN_RULES = """
            package org.drools.journal.test
            import org.drools.journal.test.Person
            rule "Adult"
            when
                Person(age >= 18)
            then
                drools.insertLogical("adult present");
            end

            rule "Greet"
            when
                String(this == "adult present")
            then
                drools.insertLogical("greeted");
            end

            rule "Log"
            when
                String(this == "greeted")
            then
            end
            """;

    @Test
    void endToEnd_twoLevelLogicalChainThenRestore_nothingFiresAndChainStillRetracts() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        KieBase kbase = new KieHelper().addContent(TWO_LEVEL_LOGICAL_CHAIN_RULES, ResourceType.DRL).build();

        try (KieSession session1 = kbase.newKieSession(null, journalEnv(storage))) {
            session1.insert(new Person("A", 20));
            assertThat(session1.fireAllRules()).isEqualTo(3);
        }

        try (KieSession session2 = kbase.newKieSession(null, journalEnv(storage))) {
            assertThat(session2.getObjects()).hasSize(3);
            assertThat(session2.fireAllRules()).isZero();

            // The whole chain is wired back into the TMS: removing the root takes it down.
            Person a = onlyPerson(session2);
            session2.delete(session2.getFactHandle(a));
            session2.fireAllRules();
            assertThat(session2.getObjects()).isEmpty();
        }
    }
}
