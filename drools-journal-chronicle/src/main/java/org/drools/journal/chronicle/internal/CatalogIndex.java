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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import net.openhft.chronicle.bytes.MethodReader;
import net.openhft.chronicle.queue.ExcerptTailer;
import net.openhft.chronicle.queue.impl.single.SingleChronicleQueue;

public final class CatalogIndex implements ChronicleCatalogWriteOps {

    private final List<String> livePages = new ArrayList<>();
    private final List<String> retiredPages = new ArrayList<>();
    /** Highest page id ever sealed, retired pages included; -1 when nothing was sealed yet. */
    private int highestPageCounter = -1;

    @Override
    public void pageSealed(final int pageId) {
        livePages.add(String.valueOf(pageId));
        if (pageId > highestPageCounter) {
            highestPageCounter = pageId;
        }
    }

    @Override
    public void compactionPrepare(final String preparingPageId, final String... replacedPageIds) {
    }

    @Override
    public void compactionCommit(final String mergedPageId, final String... replacedPageIds) {
        List<String> spliced = spliceIntoIndex(livePages, mergedPageId, replacedPageIds);
        livePages.clear();
        livePages.addAll(spliced);
        retiredPages.addAll(Arrays.asList(replacedPageIds));
    }

    public List<String> livePages() {
        return List.copyOf(livePages);
    }

    public List<String> retiredPages() {
        return List.copyOf(retiredPages);
    }

    
    public int highestPageCounter() {
        return highestPageCounter;
    }

    public static CatalogIndex build(final SingleChronicleQueue catalogQueue) {
        CatalogIndex index = new CatalogIndex();
        ExcerptTailer tailer = catalogQueue.createTailer();
        tailer.toStart();
        MethodReader reader = tailer.methodReader(index);
        while (reader.readOne()) {
            // entries processed in-place via the handler methods above
        }
        return index;
    }

    static List<String> spliceIntoIndex(final List<String> pageIndex, final String mergedId, final String... replacedIds) {
        if (replacedIds.length == 0) {
            return new ArrayList<>(pageIndex);
        }
        Set<String> idsToReplace = Set.of(replacedIds);
        List<String> result = new ArrayList<>(pageIndex.size());
        boolean mergePageAlreadyInserted = false;

        for (final String pageId : pageIndex) {
            if (idsToReplace.contains(pageId)) {
                if (!mergePageAlreadyInserted) {
                    result.add(mergedId);
                    mergePageAlreadyInserted = true;
                }
                // subsequent replaced pages collapse into the merged page: drop
            } else {
                result.add(pageId);
            }
        }
        return result;
    }
}
