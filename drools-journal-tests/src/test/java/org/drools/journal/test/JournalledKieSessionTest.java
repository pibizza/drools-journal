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

import java.io.Serializable;
import java.time.Duration;

import org.drools.journal.api.DurableSessionOption;
import org.drools.journal.api.JournalStorage;
import org.drools.journal.api.ModifyLambdaRegistry;
import org.drools.journal.core.InMemoryJournalStorage;
import org.drools.journal.core.JournalDrlPrecompiler;
import org.junit.jupiter.api.Test;
import org.kie.api.KieServices;
import org.kie.api.io.ResourceType;
import org.kie.api.runtime.Environment;
import org.kie.api.runtime.KieSession;
import org.kie.api.runtime.rule.FactHandle;
import org.kie.internal.utils.KieHelper;

import static org.assertj.core.api.Assertions.assertThat;

class JournalledKieSessionTest {

    public static class Ticket implements Serializable {
        private String status;

        public Ticket() {}
        public Ticket(final String status) { this.status = status; }
        public String getStatus() { return status; }
        public void setStatus(final String status) { this.status = status; }
        @Override public String toString() { return status; }
    }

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

    private static final String ADULT_UNLESS_ALARM_RULE = """
            package org.drools.journal.test
            import org.drools.journal.test.Person
            rule "Adult"
            when
                $p: Person(age >= 18)
                not String(this == "alarm")
            then
            end
            """;

    // The first adult to fire deletes every other fact, killing their queued, never-fired matches.
    private static final String ADULT_DELETES_OTHERS_RULE = """
            package org.drools.journal.test
            import org.drools.journal.test.Person
            rule "Adult"
            when
                $p: Person(age >= 18)
            then
                for (Object o : new java.util.ArrayList(drools.getKieRuntime().getObjects())) {
                    if (o != $p) {
                        drools.getKieRuntime().delete(drools.getKieRuntime().getFactHandle(o));
                    }
                }
            end
            """;

    private static Environment journalEnv(final JournalStorage storage) {
        Environment env = KieServices.get().newEnvironment();
        env.set(DurableSessionOption.PROPERTY_NAME, DurableSessionOption.newSession()
                .withJournalStorage(storage)
                .withCompactionInterval(Duration.ZERO));
        return env;
    }

    private static Environment journalEnv(final JournalStorage storage,
                                          final ModifyLambdaRegistry registry) {
        Environment env = KieServices.get().newEnvironment();
        env.set(DurableSessionOption.PROPERTY_NAME, DurableSessionOption.newSession()
                .withJournalStorage(storage)
                .withModifyLambdaRegistry(registry)
                .withCompactionInterval(Duration.ZERO));
        return env;
    }

    @Test
    void insertAndFire_singleFact_producesInsertMatchAndSafepoint() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();

        try (KieSession session = new KieHelper().addContent(RULE, ResourceType.DRL)
                .build().newKieSession(null, journalEnv(storage))) {
            session.insert(42);
            session.fireAllRules();
        }

        assertThat(storage).hasToString("""
                INSERT  id=1  Integer(42)
                MATCH  id=1  pkg=org.drools.journal.test  rule=ProcessFact  facts=[1]
                SAFEPOINT  seq=0
                """);
    }

    @Test
    void retract_insertedFact_producesRetractRecord() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();

        try (KieSession session = new KieHelper().addContent(RULE, ResourceType.DRL)
                .build().newKieSession(null, journalEnv(storage))) {
            FactHandle handle = session.insert(42);
            session.delete(handle);
        }

        assertThat(storage).hasToString("""
                INSERT  id=1  Integer(42)
                RETRACT  id=1
                """);
    }

    @Test
    void update_insertedFact_journalsUpdateWithSameHandleId() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();

        try (KieSession session = new KieHelper().addContent(RULE, ResourceType.DRL)
                .build().newKieSession(null, journalEnv(storage))) {
            FactHandle handle = session.insert(42);
            session.update(handle, 99);
        }

        assertThat(storage).hasToString("""
                INSERT  id=1  Integer(42)
                UPDATE  id=1  Integer(99)
                """);
    }

    @Test
    void fireAllRules_multipleMatches_matchIdsAreMonotonicallyIncreasing() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();

        try (KieSession session = new KieHelper().addContent(RULE, ResourceType.DRL)
                .build().newKieSession(null, journalEnv(storage))) {
            session.insert(1);
            session.insert(2);
            session.fireAllRules();
        }

        assertThat(storage).hasToString("""
                INSERT  id=1  Integer(1)
                INSERT  id=2  Integer(2)
                MATCH  id=1  pkg=org.drools.journal.test  rule=ProcessFact  facts=[1]
                MATCH  id=2  pkg=org.drools.journal.test  rule=ProcessFact  facts=[2]
                SAFEPOINT  seq=0
                """);
    }

    @Test
    void open_withDurationZero_disposeCompletesCleanly() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();

        KieSession session = new KieHelper().addContent(RULE, ResourceType.DRL)
                .build().newKieSession(null, journalEnv(storage));
        session.dispose();

        boolean compactorThreadAlive = Thread.getAllStackTraces().keySet().stream()
                .anyMatch(t -> "drools-journal-compactor".equals(t.getName()));
        assertThat(compactorThreadAlive).isFalse();
    }

    @Test
    void insertLogical_duringRuleFiring_recordsLogicalFlagAndJustifyingMatchId() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();

        try (KieSession session = new KieHelper().addContent(LOGICAL_RULE, ResourceType.DRL)
                .build().newKieSession(null, journalEnv(storage))) {
            session.insert(42);
            session.fireAllRules();
        }

        assertThat(storage).hasToString("""
                INSERT  id=1  Integer(42)
                INSERT  id=2  logical  justifiedBy=1  String(hello)
                MATCH  id=1  pkg=org.drools.journal.test  rule=LogicalInserter  facts=[1]  justifies=[2]
                SAFEPOINT  seq=0
                """);
    }

    @Test
    void insertLogical_twoMatchesInsertEqualObject_eachMatchRecordsTheJustifiedFact() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();

        try (KieSession session = new KieHelper().addContent(ADULT_RULE, ResourceType.DRL)
                .build().newKieSession(null, journalEnv(storage))) {
            session.insert(new Person("A1", 20));
            session.insert(new Person("A2", 30));
            session.fireAllRules();
        }

        // The second insertLogical adds a justification to the existing fact without an
        // objectInserted event: only the match record can carry it.
        assertThat(storage).hasToString("""
                INSERT  id=1  Person(A1:20)
                INSERT  id=2  Person(A2:30)
                INSERT  id=3  logical  justifiedBy=1  String(adult present)
                MATCH  id=1  pkg=org.drools.journal.test  rule=Adult  facts=[1]  justifies=[3]
                MATCH  id=2  pkg=org.drools.journal.test  rule=Adult  facts=[2]  justifies=[3]
                SAFEPOINT  seq=0
                """);
    }

    @Test
    void insert_duringRuleFiring_recordsPlainInsertWithoutJustification() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();

        try (KieSession session = new KieHelper().addContent(PLAIN_INSERT_RULE, ResourceType.DRL)
                .build().newKieSession(null, journalEnv(storage))) {
            session.insert(42);
            session.fireAllRules();
        }

        assertThat(storage).hasToString("""
                INSERT  id=1  Integer(42)
                INSERT  id=2  String(plain)
                MATCH  id=1  pkg=org.drools.journal.test  rule=PlainInserter  facts=[1]
                SAFEPOINT  seq=0
                """);
    }

    @Test
    void modifyWithPrecompiler_firesRule_writesModifyRecord() {
        String drl = """
                package org.drools.journal.test;
                import org.drools.journal.test.JournalledKieSessionTest.Ticket;

                rule "CloseTicket"
                when
                    $t : Ticket(status == "open")
                then
                    modify($t) {
                        setStatus("closed")
                    }
                end
                """;

        ModifyLambdaRegistry registry = new ModifyLambdaRegistry();
        String rewritten = JournalDrlPrecompiler.rewrite(
                drl, registry, getClass().getClassLoader());

        InMemoryJournalStorage storage = new InMemoryJournalStorage();

        try (KieSession session = new KieHelper().addContent(rewritten, ResourceType.DRL)
                .build().newKieSession(null, journalEnv(storage, registry))) {
            session.insert(new Ticket("open"));
            session.fireAllRules();
        }

        assertThat(storage).hasToString("""
                INSERT  id=1  Ticket(open)
                MODIFY  id=1  lambda=Rule_CloseTicket_modify_0
                MATCH  id=1  pkg=org.drools.journal.test  rule=CloseTicket  facts=[1]
                MATCH-DELETE  id=1
                SAFEPOINT  seq=0
                """);
    }

    @Test
    void updateAndFire_firedMatchNoLongerHolds_journalsMatchDelete() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();

        try (KieSession session = new KieHelper().addContent(PLAIN_ADULT_RULE, ResourceType.DRL)
                .build().newKieSession(null, journalEnv(storage))) {
            Person a = new Person("A", 20);
            FactHandle handle = session.insert(a);
            session.fireAllRules();
            a.setAge(15);
            session.update(handle, a);
            session.fireAllRules();
        }

        assertThat(storage).hasToString("""
                INSERT  id=1  Person(A:20)
                MATCH  id=1  pkg=org.drools.journal.test  rule=Adult  facts=[1]
                SAFEPOINT  seq=0
                UPDATE  id=1  Person(A:15)
                MATCH-DELETE  id=1
                SAFEPOINT  seq=1
                """);
    }

    @Test
    void updateAndFire_firedMatchStillHolds_deletesSupersededMatchBeforeRefire() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();

        try (KieSession session = new KieHelper().addContent(PLAIN_ADULT_RULE, ResourceType.DRL)
                .build().newKieSession(null, journalEnv(storage))) {
            Person a = new Person("A", 20);
            FactHandle handle = session.insert(a);
            session.fireAllRules();
            a.setAge(25);
            session.update(handle, a);
            session.fireAllRules();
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

    // The consequence deletes the fact its own match stands on: the match is journaled after the
    // consequence, and must still name the deleted fact by its journal id. Drools reports the
    // match's deletion after afterMatchFired, so its MATCH-DELETE follows.
    @Test
    void fireAllRules_consequenceDeletesItsOwnFact_journalsMatchNamingTheFact() {
        String drl = """
                package org.drools.journal.test
                import org.drools.journal.test.Person
                rule "Adult"
                when
                    $p: Person(age >= 18)
                then
                    delete($p);
                end
                """;
        InMemoryJournalStorage storage = new InMemoryJournalStorage();

        try (KieSession session = new KieHelper().addContent(drl, ResourceType.DRL)
                .build().newKieSession(null, journalEnv(storage))) {
            session.insert(new Person("A", 20));
            session.fireAllRules();
        }

        assertThat(storage).hasToString("""
                INSERT  id=1  Person(A:20)
                RETRACT  id=1
                MATCH  id=1  pkg=org.drools.journal.test  rule=Adult  facts=[1]
                MATCH-DELETE  id=1
                SAFEPOINT  seq=0
                """);
    }

    @Test
    void retractAndFire_factOfFiredMatch_journalsMatchDelete() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();

        try (KieSession session = new KieHelper().addContent(PLAIN_ADULT_RULE, ResourceType.DRL)
                .build().newKieSession(null, journalEnv(storage))) {
            FactHandle handle = session.insert(new Person("A", 20));
            session.fireAllRules();
            session.delete(handle);
            session.fireAllRules();
        }

        assertThat(storage).hasToString("""
                INSERT  id=1  Person(A:20)
                MATCH  id=1  pkg=org.drools.journal.test  rule=Adult  facts=[1]
                SAFEPOINT  seq=0
                RETRACT  id=1
                MATCH-DELETE  id=1
                SAFEPOINT  seq=1
                """);
    }

    @Test
    void retractAndFire_justifierOfTwoLogicalFacts_journalsRetractOfEach() {
        String drl = """
                package org.drools.journal.test
                import org.drools.journal.test.Person
                rule "Adult"
                when
                    $p: Person(age >= 18)
                then
                    drools.insertLogical("first");
                    drools.insertLogical("second");
                end
                """;
        InMemoryJournalStorage storage = new InMemoryJournalStorage();

        try (KieSession session = new KieHelper().addContent(drl, ResourceType.DRL)
                .build().newKieSession(null, journalEnv(storage))) {
            FactHandle handle = session.insert(new Person("A", 20));
            session.fireAllRules();
            session.delete(handle);
            session.fireAllRules();
        }

        assertThat(storage).hasToString("""
                INSERT  id=1  Person(A:20)
                INSERT  id=2  logical  justifiedBy=1  String(first)
                INSERT  id=3  logical  justifiedBy=1  String(second)
                MATCH  id=1  pkg=org.drools.journal.test  rule=Adult  facts=[1]  justifies=[2,3]
                SAFEPOINT  seq=0
                RETRACT  id=1
                MATCH-DELETE  id=1
                RETRACT  id=2
                RETRACT  id=3
                SAFEPOINT  seq=1
                """);
    }

    @Test
    void insertAndFire_negatedFactArrives_journalsMatchDelete() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();

        try (KieSession session = new KieHelper().addContent(ADULT_UNLESS_ALARM_RULE, ResourceType.DRL)
                .build().newKieSession(null, journalEnv(storage))) {
            session.insert(new Person("A", 20));
            session.fireAllRules();
            session.insert("alarm");
            session.fireAllRules();
        }

        assertThat(storage).hasToString("""
                INSERT  id=1  Person(A:20)
                MATCH  id=1  pkg=org.drools.journal.test  rule=Adult  facts=[1]
                SAFEPOINT  seq=0
                INSERT  id=2  String(alarm)
                MATCH-DELETE  id=1
                SAFEPOINT  seq=1
                """);
    }

    @Test
    void updateAndFire_unwatchedPropertyChanged_journalsNoMatchDelete() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();

        try (KieSession session = new KieHelper().addContent(PLAIN_ADULT_RULE, ResourceType.DRL)
                .build().newKieSession(null, journalEnv(storage))) {
            Person a = new Person("A", 20);
            FactHandle handle = session.insert(a);
            session.fireAllRules();
            a.setAge(25);
            session.update(handle, a, "name");
            session.fireAllRules();
        }

        assertThat(storage).hasToString("""
                INSERT  id=1  Person(A:20)
                MATCH  id=1  pkg=org.drools.journal.test  rule=Adult  facts=[1]
                SAFEPOINT  seq=0
                UPDATE  id=1  Person(A:25)
                SAFEPOINT  seq=1
                """);
    }

    @Test
    void fireAllRules_queuedMatchKilledBeforeFiring_journalsNoMatchDelete() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();

        try (KieSession session = new KieHelper().addContent(ADULT_DELETES_OTHERS_RULE, ResourceType.DRL)
                .build().newKieSession(null, journalEnv(storage))) {
            session.insert(new Person("A1", 20));
            session.insert(new Person("A2", 30));
            session.fireAllRules();
        }

        assertThat(storage).hasToString("""
                INSERT  id=1  Person(A1:20)
                INSERT  id=2  Person(A2:30)
                RETRACT  id=2
                MATCH  id=1  pkg=org.drools.journal.test  rule=Adult  facts=[1]
                SAFEPOINT  seq=0
                """);
    }
}
