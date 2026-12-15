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
package org.drools.journal.chronicle.internal;

public interface ChronicleCatalogWriteOps {
    /**
     * A session page was closed by a safepoint and is now part of the live sequence.
     * Pages are registered only when sealed, never when opened (ADR-0005 rule 3, ADR-0006).
     */
    void pageSealed(int pageId);
    void compactionPrepare(String preparingPageId, String... replacedPageIds);
    void compactionCommit(String mergedPageId, String... replacedPageIds);
}
