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
 * Written when an existing fact gets a new state through {@code update()} with no
 * precompiled modify lambda to record as a {@link ModifyRecord}. Carries the full new
 * state of the fact.
 *
 * <p>An {@code UpdateRecord} states that the fact is already alive: its birth is the
 * earlier {@link InsertRecord} with the same id. A reader never has to look for that
 * insert to tell a birth from a state change.
 *
 * @param factHandleId fact being updated
 * @param payload      serialized new state of the fact
 */
public record UpdateRecord(
        long factHandleId,
        Payload payload) implements JournalRecord {
}
