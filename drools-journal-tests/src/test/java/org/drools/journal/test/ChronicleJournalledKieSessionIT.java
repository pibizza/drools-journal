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

import java.nio.file.Path;
import java.time.Duration;
import java.util.Collection;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.drools.journal.api.DurabilityMode;
import org.drools.journal.api.DurableSessionOption;
import org.drools.journal.api.JournalRecord;
import org.drools.journal.api.JournalScanner;
import org.drools.journal.api.JournalStorage;
import org.drools.journal.api.ModifyLambdaRegistry;
import org.drools.journal.api.ModifyRecord;
import org.drools.journal.chronicle.ChronicleJournalStorage;
import org.drools.journal.core.JournalDrlPrecompiler;
import org.drools.journal.core.JournalledKieSession;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.kie.api.KieBase;
import org.kie.api.KieServices;
import org.kie.api.io.ResourceType;
import org.kie.api.runtime.Environment;
import org.kie.api.runtime.KieSession;
import org.kie.internal.utils.KieHelper;

import static org.assertj.core.api.Assertions.assertThat;

class ChronicleJournalledKieSessionIT {

    public static class Ticket implements java.io.Serializable {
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

    @TempDir
    Path tempDir;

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
    void openFireDispose_thenReopen_restoresFact_andRuleDoesNotRefire() {
        final KieBase kbase = new KieHelper().addContent(RULE, ResourceType.DRL).build();
        final String journalPath = tempDir.resolve("chronicle-journal").toString();

        try (ChronicleJournalStorage storage = ChronicleJournalStorage.atPath(journalPath);
             KieSession session = kbase.newKieSession(null, journalEnv(storage))) {
            session.insert(42);
            final int fired = session.fireAllRules();
            assertThat(fired).isEqualTo(1);
        }

        try (ChronicleJournalStorage storage = ChronicleJournalStorage.atPath(journalPath);
             KieSession session = kbase.newKieSession(null, journalEnv(storage))) {
            assertThat(session.getObjects()).singleElement().isEqualTo(42);
            final int fired = session.fireAllRules();
            assertThat(fired).isEqualTo(0);
        }
    }

    @Test
    void multiSession_insertsAccumulate_acrossRestarts() {
        final KieBase kbase = new KieHelper().addContent(RULE, ResourceType.DRL).build();
        final String journalPath = tempDir.resolve("multi-session").toString();

        try (ChronicleJournalStorage storage = ChronicleJournalStorage.atPath(journalPath);
             KieSession session = kbase.newKieSession(null, journalEnv(storage))) {
            session.insert(1);
            session.fireAllRules();
        }

        try (ChronicleJournalStorage storage = ChronicleJournalStorage.atPath(journalPath);
             KieSession session = kbase.newKieSession(null, journalEnv(storage))) {
            assertThat(session.getObjects()).singleElement().isEqualTo(1);
            session.insert(2);
            session.fireAllRules();
        }

        try (ChronicleJournalStorage storage = ChronicleJournalStorage.atPath(journalPath);
             KieSession session = kbase.newKieSession(null, journalEnv(storage))) {
            final java.util.Collection<Object> objects = (java.util.Collection<Object>) session.getObjects();
            assertThat(objects).containsExactlyInAnyOrder(1, 2);
        }
    }

    @Test
    void restart_insertWithoutFire_isNeverRestoredNorSealedLater() {
        KieBase kbase = new KieHelper().addContent(RULE, ResourceType.DRL).build();
        String journalPath = tempDir.resolve("unsealed-restart").toString();

        try (ChronicleJournalStorage storage = ChronicleJournalStorage.atPath(journalPath);
             KieSession session1 = kbase.newKieSession(null, journalEnv(storage))) {
            session1.insert(1);
            session1.fireAllRules();   // sealed
            session1.insert(2);        // unsealed: no fireAllRules() before the restart
        }

        // ADR-0006: an unsealed page is never restored...
        try (ChronicleJournalStorage storage = ChronicleJournalStorage.atPath(journalPath);
             KieSession session2 = kbase.newKieSession(null, journalEnv(storage))) {
            assertThat(session2.getObjects()).singleElement().isEqualTo(1);
            // ...and a later safepoint must never seal it. No new insert here: a new fact
            // would reuse the unsealed insert's handle id and hide the leak on restore.
            session2.fireAllRules();
        }

        try (ChronicleJournalStorage storage = ChronicleJournalStorage.atPath(journalPath);
             KieSession session3 = kbase.newKieSession(null, journalEnv(storage))) {
            assertThat(session3.getObjects()).singleElement().isEqualTo(1);
        }
    }

    @Test
    void compactNow_snapshotModeTwice_restoresEachFactOnce() {
        KieBase kbase = new KieHelper().addContent(RULE, ResourceType.DRL).build();
        String journalPath = tempDir.resolve("snapshot-twice").toString();
        String firstMergedPageId;

        try (ChronicleJournalStorage storage = ChronicleJournalStorage.atPath(journalPath);
             KieSession session = kbase.newKieSession(null, snapshotEnv(storage))) {
            session.insert(1);
            session.fireAllRules();                       // page "0"
            session.insert(2);
            session.fireAllRules();                       // page "1"
            ((JournalledKieSession) session).compactNow(); // cycle 1: "0" + "1" -> m1

            // The open page is never live (ADR-0005 rule 3), so only m1 is listed.
            assertThat(storage.indexStatus().livePageIds()).singleElement()
                    .satisfies(id -> assertThat(id).startsWith("m-"));
            firstMergedPageId = storage.indexStatus().livePageIds().get(0);

            session.insert(3);
            session.fireAllRules();                       // page "2"
            ((JournalledKieSession) session).compactNow(); // cycle 2: m1 + "2" -> m2
        }

        // Reopen from disk: the index is rebuilt by replaying the catalog queue.
        try (ChronicleJournalStorage storage = ChronicleJournalStorage.atPath(journalPath)) {
            // m2 already holds m1's facts, so m1 must be retired (#75).
            assertThat(storage.indexStatus().retiredPageIds()).contains(firstMergedPageId);
            assertThat(storage.indexStatus().livePageIds()).singleElement()
                    .satisfies(id -> assertThat(id).startsWith("m-").isNotEqualTo(firstMergedPageId));

            // Restore in JOURNAL mode, as in the InMemory SNAPSHOT test: SNAPSHOT restore is #65.
            try (KieSession session = kbase.newKieSession(null, journalEnv(storage))) {
                @SuppressWarnings("unchecked")
                Collection<Object> objects = (Collection<Object>) session.getObjects();
                assertThat(objects).containsExactlyInAnyOrder(1, 2, 3);
                assertThat(session.fireAllRules()).isZero();
            }
        }
    }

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

    @Test
    void compactNow_snapshotModeTwoJustifications_logicalFactSurvivesLosingOneAfterReopen() {
        KieBase kbase = new KieHelper().addContent(ADULT_RULE, ResourceType.DRL).build();
        String journalPath = tempDir.resolve("snapshot-two-justifications").toString();

        try (ChronicleJournalStorage storage = ChronicleJournalStorage.atPath(journalPath);
             KieSession session = kbase.newKieSession(null, snapshotEnv(storage))) {
            session.insert(new Person("A1", 20));
            session.fireAllRules();                       // page "0": logical fact, first justification
            session.insert(new Person("A2", 30));
            session.fireAllRules();                       // page "1": second justification only
            ((JournalledKieSession) session).compactNow(); // "0" + "1" -> merged page
        }

        // The merged page must carry both justifications through Chronicle.
        try (ChronicleJournalStorage storage = ChronicleJournalStorage.atPath(journalPath);
             KieSession session = kbase.newKieSession(null, journalEnv(storage))) {
            assertThat(session.getObjects(o -> o instanceof String)).singleElement().isEqualTo("adult present");
            assertThat(session.fireAllRules()).isZero();

            Person a1 = (Person) session.getObjects(o -> o instanceof Person p && p.getName().equals("A1"))
                    .iterator().next();
            a1.setAge(10);
            session.update(session.getFactHandle(a1), a1);
            session.fireAllRules();
            assertThat(session.getObjects(o -> o instanceof String)).singleElement().isEqualTo("adult present");
        }
    }

    private static final String MODIFY_RULE = """
            package org.drools.journal.test;
            import org.drools.journal.test.ChronicleJournalledKieSessionIT.Ticket;

            rule "CloseTicket"
            when
                $t : Ticket(status == "open")
            then
                modify($t) {
                    setStatus("closed")
                }
            end
            """;

    @Test
    void modifyWithPrecompiler_chronicleBackend_writesModifyRecord() {
        ModifyLambdaRegistry registry = new ModifyLambdaRegistry();
        String rewritten = JournalDrlPrecompiler.rewrite(
                MODIFY_RULE, registry, getClass().getClassLoader());
        KieBase kbase = new KieHelper().addContent(rewritten, ResourceType.DRL).build();
        String journalPath = tempDir.resolve("modify-write").toString();

        try (ChronicleJournalStorage storage = ChronicleJournalStorage.atPath(journalPath);
             KieSession session = kbase.newKieSession(null, journalEnv(storage, registry))) {
            session.insert(new Ticket("open"));
            session.fireAllRules();

            try (JournalScanner scanner = storage.scan(0)) {
                boolean found = false;
                while (scanner.hasNext()) {
                    if (scanner.next() instanceof ModifyRecord mr) {
                        assertThat(mr.lambdaClassRef()).isEqualTo("Rule_CloseTicket_modify_0");
                        found = true;
                    }
                }
                assertThat(found).isTrue();
            }
        }
    }

    @Test
    void modifyWithPrecompiler_chronicleBackend_restoresModifiedFact() {
        ModifyLambdaRegistry registry = new ModifyLambdaRegistry();
        String rewritten = JournalDrlPrecompiler.rewrite(
                MODIFY_RULE, registry, getClass().getClassLoader());
        KieBase kbase = new KieHelper().addContent(rewritten, ResourceType.DRL).build();
        String journalPath = tempDir.resolve("modify-restore").toString();

        try (ChronicleJournalStorage storage = ChronicleJournalStorage.atPath(journalPath);
             KieSession session = kbase.newKieSession(null, journalEnv(storage, registry))) {
            session.insert(new Ticket("open"));
            session.fireAllRules();
        }

        ModifyLambdaRegistry freshRegistry = new ModifyLambdaRegistry();
        String freshRewritten = JournalDrlPrecompiler.rewrite(
                MODIFY_RULE, freshRegistry, getClass().getClassLoader());
        KieBase freshKbase = new KieHelper().addContent(freshRewritten, ResourceType.DRL).build();

        try (ChronicleJournalStorage storage = ChronicleJournalStorage.atPath(journalPath);
             KieSession session = freshKbase.newKieSession(null, journalEnv(storage, freshRegistry))) {
            Ticket restored = (Ticket) session.getObjects().iterator().next();
            assertThat(restored.getStatus()).isEqualTo("closed");
        }
    }

    @Test
    void insertAndFire_externalRefMode_restoresFactThroughLoader() {
        Map<String, Object> externalStore = new ConcurrentHashMap<>();
        KieBase kbase = new KieHelper().addContent(RULE, ResourceType.DRL).build();
        String journalPath = tempDir.resolve("external-ref").toString();

        try (ChronicleJournalStorage storage = ChronicleJournalStorage.atPath(journalPath)) {
            Environment env = KieServices.get().newEnvironment();
            env.set(DurableSessionOption.PROPERTY_NAME, DurableSessionOption.newSession()
                    .withJournalStorage(storage)
                    .withCompactionInterval(Duration.ZERO)
                    .withExternalRefStorage(
                            fact -> {
                                String key = "ext-" + fact;
                                externalStore.put(key, fact);
                                return key;
                            },
                            ref -> externalStore.get(ref.dbKey())));
            try (KieSession session = kbase.newKieSession(null, env)) {
                session.insert(42);
                session.fireAllRules();
            }
        }

        assertThat(externalStore).containsEntry("ext-42", 42);

        try (ChronicleJournalStorage storage = ChronicleJournalStorage.atPath(journalPath)) {
            Environment env = KieServices.get().newEnvironment();
            env.set(DurableSessionOption.PROPERTY_NAME, DurableSessionOption.newSession()
                    .withJournalStorage(storage)
                    .withCompactionInterval(Duration.ZERO)
                    .withExternalRefStorage(
                            fact -> "ext-" + fact,
                            ref -> externalStore.get(ref.dbKey())));
            try (KieSession session = kbase.newKieSession(null, env)) {
                assertThat(session.getObjects()).singleElement().isEqualTo(42);
                int fired = session.fireAllRules();
                assertThat(fired).isEqualTo(0);
            }
        }
    }
}
