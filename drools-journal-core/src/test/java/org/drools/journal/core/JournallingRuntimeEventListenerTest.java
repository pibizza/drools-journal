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

import java.util.Map;

import org.drools.core.common.DefaultFactHandle;
import org.drools.core.common.EqualityKey;
import org.drools.core.common.InternalFactHandle;
import org.drools.journal.api.InsertRecord;
import org.junit.jupiter.api.Test;
import org.kie.api.definition.rule.Rule;
import org.kie.api.event.rule.ObjectDeletedEvent;
import org.kie.api.event.rule.ObjectInsertedEvent;
import org.kie.api.event.rule.ObjectUpdatedEvent;
import org.kie.api.runtime.KieRuntime;
import org.kie.api.runtime.rule.FactHandle;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class JournallingRuntimeEventListenerTest {

    @Test
    void objectInserted_withNoActiveActivation_appendsNonLogicalInsertRecord() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        JournallingRuntimeEventListener listener = new JournallingRuntimeEventListener(
                storage, new EmbedStrategy());

        DefaultFactHandle handle = new DefaultFactHandle(42L, "hello");
        listener.objectInserted(insertedEvent(handle, "hello"));

        // The journal assigns its own fact id; the handle id 42 is not journaled.
        assertThat(storage).hasToString("""
                INSERT  id=1  String(hello)
                """);
    }

    @Test
    void objectDeleted_appendsRetractRecord() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        JournallingRuntimeEventListener listener = new JournallingRuntimeEventListener(
                storage, new EmbedStrategy());

        DefaultFactHandle handle = new DefaultFactHandle(42L, "hello");
        listener.objectInserted(insertedEvent(handle, "hello"));
        listener.objectDeleted(deletedEvent(handle, "hello"));

        assertThat(storage).hasToString("""
                INSERT  id=1  String(hello)
                RETRACT  id=1
                """);
    }

    @Test
    void objectDeleted_handleNeverInserted_throws() {
        JournallingRuntimeEventListener listener = new JournallingRuntimeEventListener(
                new InMemoryJournalStorage(), new EmbedStrategy());

        DefaultFactHandle handle = new DefaultFactHandle(42L, "hello");

        assertThatThrownBy(() -> listener.objectDeleted(deletedEvent(handle, "hello")))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void factEvents_afterRestore_useRestoredJournalIdsAndContinueAfterTheLastOne() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        JournallingRuntimeEventListener listener = new JournallingRuntimeEventListener(
                storage, new EmbedStrategy());
        // The restore re-inserted journal fact 2 under handle 1; the journal's highest fact id is 3.
        listener.resumeAfterRestore(Map.of(1L, 2L), 3L, Map.of(), 0L);

        DefaultFactHandle restored = new DefaultFactHandle(1L, "restored");
        DefaultFactHandle fresh = new DefaultFactHandle(2L, "fresh");
        listener.objectInserted(insertedEvent(fresh, "fresh"));
        listener.objectDeleted(deletedEvent(restored, "restored"));

        assertThat(storage).hasToString("""
                INSERT  id=4  String(fresh)
                RETRACT  id=2
                """);
    }

    @Test
    void objectInserted_justifiedHandleWithActiveActivation_appendsLogicalInsertRecord() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        JournallingRuntimeEventListener listener = new JournallingRuntimeEventListener(
                storage, new EmbedStrategy());

        listener.setCurrentActivationId(99L);
        DefaultFactHandle handle = new DefaultFactHandle(42L, "hello");
        handle.setEqualityKey(equalityKey(handle, EqualityKey.JUSTIFIED));
        listener.objectInserted(insertedEvent(handle, "hello"));

        InsertRecord record = (InsertRecord) storage.currentPage().records.get(0);
        assertThat(record.logical()).isTrue();
        assertThat(record.justifyingRuleMatchId()).isEqualTo(99L);
    }

    @Test
    void objectInserted_statedHandleWithActiveActivation_appendsNonLogicalInsertRecord() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        JournallingRuntimeEventListener listener = new JournallingRuntimeEventListener(
                storage, new EmbedStrategy());

        listener.setCurrentActivationId(99L);
        DefaultFactHandle handle = new DefaultFactHandle(42L, "hello");
        listener.objectInserted(insertedEvent(handle, "hello"));

        InsertRecord record = (InsertRecord) storage.currentPage().records.get(0);
        assertThat(record.logical()).isFalse();
        assertThat(record.justifyingRuleMatchId()).isEqualTo(-1L);
    }

    private static EqualityKey equalityKey(final DefaultFactHandle handle, final int status) {
        return new EqualityKey(handle, status) {
            @Override public InternalFactHandle getLogicalFactHandle() { return handle; }
            @Override public void setLogicalFactHandle(final InternalFactHandle logicalFactHandle) {}
        };
    }

    @Test
    void objectUpdated_withStagedModify_writesModifyRecord() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        JournallingRuntimeEventListener listener = new JournallingRuntimeEventListener(
                storage, new EmbedStrategy());

        DefaultFactHandle handle = new DefaultFactHandle(42L, "old");
        listener.objectInserted(insertedEvent(handle, "old"));
        listener.stageModify("Rule_Test_modify_0", new Object[]{ 30, "Bob" });
        listener.objectUpdated(updatedEvent(handle, "updated", "old"));

        assertThat(storage).hasToString("""
                INSERT  id=1  String(old)
                MODIFY  id=1  lambda=Rule_Test_modify_0
                """);
    }

    @Test
    void objectUpdated_withoutStagedModify_writesUpdateRecord() {
        InMemoryJournalStorage storage = new InMemoryJournalStorage();
        JournallingRuntimeEventListener listener = new JournallingRuntimeEventListener(
                storage, new EmbedStrategy());

        DefaultFactHandle handle = new DefaultFactHandle(42L, "old");
        listener.objectInserted(insertedEvent(handle, "old"));
        listener.objectUpdated(updatedEvent(handle, "updated", "old"));

        assertThat(storage).hasToString("""
                INSERT  id=1  String(old)
                UPDATE  id=1  String(updated)
                """);
    }

    private static ObjectInsertedEvent insertedEvent(final FactHandle handle, final Object object) {
        return new ObjectInsertedEvent() {
            @Override public FactHandle getFactHandle() { return handle; }
            @Override public Object getObject() { return object; }
            @Override public Rule getRule() { return null; }
            @Override public KieRuntime getKieRuntime() { return null; }
        };
    }

    private static ObjectDeletedEvent deletedEvent(final FactHandle handle, final Object oldObject) {
        return new ObjectDeletedEvent() {
            @Override public FactHandle getFactHandle() { return handle; }
            @Override public Object getOldObject() { return oldObject; }
            @Override public Rule getRule() { return null; }
            @Override public KieRuntime getKieRuntime() { return null; }
        };
    }

    private static ObjectUpdatedEvent updatedEvent(final FactHandle handle, final Object object, final Object oldObject) {
        return new ObjectUpdatedEvent() {
            @Override public FactHandle getFactHandle() { return handle; }
            @Override public Object getObject() { return object; }
            @Override public Object getOldObject() { return oldObject; }
            @Override public Rule getRule() { return null; }
            @Override public KieRuntime getKieRuntime() { return null; }
        };
    }
}
