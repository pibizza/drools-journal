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

import java.util.List;

/**
 * The page index of a journal, derived from its catalog.
 *
 * @param livePageIds    sealed pages that have not been replaced by a compaction commit,
 *                       in journal order. A page is sealed when a safepoint closes it
 *                       (session page) or when its compaction commit is written (merged
 *                       page). The open page a session is writing to is never listed:
 *                       an unsealed page is never restored (ADR-0005 rule 3, ADR-0006).
 * @param retiredPageIds pages replaced by a compaction commit. They are no longer part of
 *                       the live sequence and may be physically deleted.
 */
public record IndexStatus(List<String> livePageIds, List<String> retiredPageIds) {}
