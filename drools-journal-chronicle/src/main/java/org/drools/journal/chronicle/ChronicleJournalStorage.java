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
package org.drools.journal.chronicle;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.stream.Stream;

import net.openhft.chronicle.core.io.IOTools;

import net.openhft.chronicle.queue.ExcerptAppender;
import net.openhft.chronicle.queue.impl.single.SingleChronicleQueue;
import net.openhft.chronicle.queue.impl.single.SingleChronicleQueueBuilder;
import org.drools.journal.api.IndexStatus;
import org.drools.journal.api.InsertRecord;
import org.drools.journal.api.JournalRecord;
import org.drools.journal.api.JournalScanner;
import org.drools.journal.api.JournalStorage;
import org.drools.journal.api.ModifyRecord;
import org.drools.journal.api.PageContext;
import org.drools.journal.api.PageRollStrategies;
import org.drools.journal.api.PageRollStrategy;
import org.drools.journal.api.Payload;
import org.drools.journal.api.RetractRecord;
import org.drools.journal.api.RuleMatchDeleteRecord;
import org.drools.journal.api.RollDecision;
import org.drools.journal.api.RuleMatchRecord;
import org.drools.journal.api.SafepointRecord;
import org.drools.journal.api.UpdateRecord;
import org.drools.journal.chronicle.internal.CatalogIndex;
import org.drools.journal.chronicle.internal.ChronicleCatalogWriteOps;
import org.drools.journal.chronicle.internal.ChronicleDataWriteOps;
import org.drools.journal.chronicle.internal.PayloadCodec;

public final class ChronicleJournalStorage implements JournalStorage {

    private final Path rootDir;
    private final SingleChronicleQueue catalogQueue;
    private final ChronicleCatalogWriteOps catalogWriter;
    private final PageRollStrategy rollStrategy;
    private SingleChronicleQueue activePageQueue;
    private ChronicleDataWriteOps sessionWriter;
    private int pageIdCounter;
    private String currentPageId;
    private long lastWrittenPosition;
    private long safepointSequenceNo;
    private long currentPageBytes;
    private long currentRecordCount;
    private boolean empty;
    private boolean closed;

    private ChronicleJournalStorage(final Path rootDir,
                                    final SingleChronicleQueue catalogQueue,
                                    final ChronicleCatalogWriteOps catalogWriter,
                                    final SingleChronicleQueue activePageQueue,
                                    final ChronicleDataWriteOps sessionWriter,
                                    final PageRollStrategy rollStrategy,
                                    final int pageIdCounter,
                                    final String currentPageId,
                                    final long lastWrittenPosition,
                                    final boolean empty) {
        this.rootDir = rootDir;
        this.catalogQueue = catalogQueue;
        this.catalogWriter = catalogWriter;
        this.activePageQueue = activePageQueue;
        this.sessionWriter = sessionWriter;
        this.rollStrategy = rollStrategy;
        this.pageIdCounter = pageIdCounter;
        this.currentPageId = currentPageId;
        this.lastWrittenPosition = lastWrittenPosition;
        this.empty = empty;
    }

    public static ChronicleJournalStorage atPath(final String path) {
        return atPath(path, PageRollStrategies.safepointOnly());
    }

    /**
     * Opens the journal at {@code path}, creating it if needed. The catalog is the single
     * source of truth: a page is sealed if and only if the catalog lists it. The session
     * always starts on page {@code highestSealed + 1}, and any page directory beyond the
     * last sealed id is unsealed by definition and is deleted (ADR-0006).
     *
     * <p>Assumes a single writer per journal: opening a journal that another process is
     * still writing would delete that process's open page.
     */
    public static ChronicleJournalStorage atPath(final String path, final PageRollStrategy rollStrategy) {
        Path rootDir = Path.of(path);
        SingleChronicleQueue catalogQueue = openQueue(rootDir.resolve("catalog"));
        CatalogIndex index = CatalogIndex.build(catalogQueue);

        // highestPageCounter() covers every page ever sealed, including retired ones whose
        // directory is gone, so a retired id is never reused. It is -1 for an empty catalog.
        int pageId = index.highestPageCounter() + 1;
        deleteUnsealedPages(rootDir, pageId);
        String pageIdText = String.valueOf(pageId);
        SingleChronicleQueue pageQueue = openQueue(pageDir(rootDir, pageIdText));
        return new ChronicleJournalStorage(rootDir, catalogQueue, newCatalogWriter(catalogQueue),
                pageQueue, newDataWriter(pageQueue), rollStrategy,
                pageId, pageIdText, -1L, index.livePages().isEmpty());
    }

    /** Deletes every session page directory with id {@code >= firstUnsealedId}. */
    private static void deleteUnsealedPages(final Path rootDir, final int firstUnsealedId) {
        try (Stream<Path> dirs = Files.list(rootDir)) {
            for (Path dir : (Iterable<Path>) dirs::iterator) {
                String name = dir.getFileName().toString();
                if (name.startsWith("page-")
                        && numericPageId(name.substring("page-".length())) >= firstUnsealedId) {
                    IOTools.shallowDeleteDirWithFiles(dir.toFile());
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Cannot list journal directory " + rootDir, e);
        }
    }

    /** Session page ids are integers; merged pages ("m-…") are not and are skipped. */
    private static int numericPageId(final String id) {
        try {
            return Integer.parseInt(id);
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    @Override
    public long insert(final long factHandleId, final Payload payload) {
        empty = false;
        byte[] encoded = PayloadCodec.encode(payload);
        sessionWriter.insert(factHandleId, encoded);
        lastWrittenPosition = activeAppender().lastIndexAppended();
        maybeRoll(new InsertRecord(factHandleId, false, -1L, payload), encoded.length + 8);
        return lastWrittenPosition;
    }

    @Override
    public long insertLogical(final long factHandleId, final Payload payload, final long justifyingRuleMatchId) {
        byte[] encoded = PayloadCodec.encode(payload);
        sessionWriter.insertLogical(factHandleId, encoded, justifyingRuleMatchId);
        lastWrittenPosition = activeAppender().lastIndexAppended();
        maybeRoll(new InsertRecord(factHandleId, true, justifyingRuleMatchId, payload), encoded.length + 16);
        return lastWrittenPosition;
    }

    @Override
    public long retract(final long factHandleId) {
        sessionWriter.retract(factHandleId);
        lastWrittenPosition = activeAppender().lastIndexAppended();
        maybeRoll(new RetractRecord(factHandleId), 8);
        return lastWrittenPosition;
    }

    @Override
    public long update(final long factHandleId, final Payload payload) {
        byte[] encoded = PayloadCodec.encode(payload);
        sessionWriter.update(factHandleId, encoded);
        lastWrittenPosition = activeAppender().lastIndexAppended();
        maybeRoll(new UpdateRecord(factHandleId, payload), encoded.length + 8);
        return lastWrittenPosition;
    }

    @Override
    public long modify(final long factHandleId, final String lambdaClassRef, final byte[] params) {
        sessionWriter.modify(factHandleId, lambdaClassRef, params);
        lastWrittenPosition = activeAppender().lastIndexAppended();
        maybeRoll(new ModifyRecord(factHandleId, lambdaClassRef, params), params.length + 8);
        return lastWrittenPosition;
    }

    @Override
    public long ruleMatch(final long id, final String packageName, final String ruleName, final long[] factHandleIds,
                          final long[] justifiedFactHandleIds) {
        sessionWriter.ruleMatch(id, packageName, ruleName, factHandleIds, justifiedFactHandleIds);
        lastWrittenPosition = activeAppender().lastIndexAppended();
        maybeRoll(new RuleMatchRecord(id, packageName, ruleName, factHandleIds, justifiedFactHandleIds),
                (factHandleIds.length + justifiedFactHandleIds.length) * 8 + 8);
        return lastWrittenPosition;
    }

    @Override
    public long ruleMatchDelete(final long ruleMatchId) {
        sessionWriter.ruleMatchDelete(ruleMatchId);
        lastWrittenPosition = activeAppender().lastIndexAppended();
        maybeRoll(new RuleMatchDeleteRecord(ruleMatchId), 8);
        return lastWrittenPosition;
    }

    @Override
    public long compactionPrepare(final String preparingPageId, final String[] replacedPageIds) {
        catalogWriter.compactionPrepare(preparingPageId, replacedPageIds);
        return catalogAppender().lastIndexAppended();
    }

    @Override
    public long compactionCommit(final String mergedPageId, final String[] replacedPageIds) {
        catalogWriter.compactionCommit(mergedPageId, replacedPageIds);
        return catalogAppender().lastIndexAppended();
    }

    @Override
    public void safepoint() {
        if (currentRecordCount == 0) {
            return;
        }
        long seqNo = safepointSequenceNo++;
        long ts = System.currentTimeMillis();
        sessionWriter.safepoint(seqNo, ts);
        lastWrittenPosition = activeAppender().lastIndexAppended();
        // The page is sealed: only now does it enter the catalog (ADR-0005 rule 3).
        catalogWriter.pageSealed(pageIdCounter);
        roll();
    }

    @Override
    public void discardUnsealed() {
        // Drop the unsealed page and start it again, empty, under the same id: the open
        // page id always stays highestSealed + 1.
        if (currentRecordCount > 0) {
            activePageQueue.close();
            IOTools.shallowDeleteDirWithFiles(pageDir(rootDir, currentPageId).toFile());
            currentPageBytes = 0;
            currentRecordCount = 0;
            activePageQueue = openQueue(pageDir(rootDir, currentPageId));
            sessionWriter = newDataWriter(activePageQueue);
        }
    }

    @Override
    public JournalScanner scan(final long fromPosition) {
        return MultiQueueScanner.create(rootDir, catalogQueue);
    }

    @Override
    public boolean isEmpty() {
        return empty;
    }

    @Override
    public long latestPosition() {
        return lastWrittenPosition;
    }

    @Override
    public void writeMergedPage(final String pageId, final List<JournalRecord> records) {
        try (SingleChronicleQueue mergedQueue = openQueue(pageDir(rootDir, pageId))) {
            ChronicleDataWriteOps w = newDataWriter(mergedQueue);
            for (JournalRecord record : records) {
                writeRecord(w, record);
            }
        }
    }

    @Override
    public void retirePages(final String... pageIds) {
        for (final String pageId : pageIds) {
            Path pageDir = rootDir.resolve("page-" + pageId);
            if (Files.exists(pageDir)) {
                IOTools.shallowDeleteDirWithFiles(pageDir.toFile());
            }
        }
    }

    @Override
    public void close() {
        if (!closed) {
            closed = true;
            activePageQueue.close();
            catalogQueue.close();
        }
    }

    private ExcerptAppender activeAppender() {
        return activePageQueue.acquireAppender();
    }

    private ExcerptAppender catalogAppender() {
        return catalogQueue.acquireAppender();
    }

    private void maybeRoll(final JournalRecord record, final long estimatedBytes) {
        currentPageBytes += estimatedBytes;
        currentRecordCount++;
        PageContext ctx = new PageContextSnapshot(record, currentPageBytes, currentRecordCount);
        if (rollStrategy.decide(ctx) == RollDecision.ROLL) {
            // A roll without a safepoint would create a page that is never sealed, so its
            // records would silently vanish. Size/count rolling is unsupported (ADR-0005).
            throw new UnsupportedOperationException(
                    "PageRollStrategy requested a roll without a safepoint; only "
                            + "PageRollStrategies.safepointOnly() is supported (ADR-0005)");
        }
    }

    /** Closes the current page and opens the next one. Never touches the catalog. */
    private void roll() {
        activePageQueue.close();
        ++pageIdCounter;
        currentPageId = String.valueOf(pageIdCounter);
        currentPageBytes = 0;
        currentRecordCount = 0;
        activePageQueue = openQueue(pageDir(rootDir, currentPageId));
        sessionWriter = newDataWriter(activePageQueue);
    }

    private static Path pageDir(final Path rootDir, final String pageId) {
        return rootDir.resolve("page-" + pageId);
    }

    private static ChronicleCatalogWriteOps newCatalogWriter(final SingleChronicleQueue catalogQueue) {
        return catalogQueue.acquireAppender().methodWriter(ChronicleCatalogWriteOps.class);
    }

    private static SingleChronicleQueue openQueue(final Path path) {
        return SingleChronicleQueueBuilder.binary(path).build();
    }

    private static ChronicleDataWriteOps newDataWriter(final SingleChronicleQueue queue) {
        return queue.acquireAppender().methodWriter(ChronicleDataWriteOps.class);
    }

    private static void writeRecord(final ChronicleDataWriteOps w, final JournalRecord record) {
        switch (record) {
            case InsertRecord ir when !ir.logical() ->
                    w.insert(ir.factHandleId(), PayloadCodec.encode(ir.payload()));
            case InsertRecord ir ->
                    w.insertLogical(ir.factHandleId(), PayloadCodec.encode(ir.payload()), ir.justifyingRuleMatchId());
            case RetractRecord rr ->
                    w.retract(rr.factHandleId());
            case UpdateRecord ur ->
                    w.update(ur.factHandleId(), PayloadCodec.encode(ur.payload()));
            case ModifyRecord mr ->
                    w.modify(mr.factHandleId(), mr.lambdaClassRef(), mr.parameters());
            case RuleMatchRecord rm ->
                    w.ruleMatch(rm.id(), rm.packageName(), rm.ruleName(), rm.factHandleIds(), rm.justifiedFactHandleIds());
            case RuleMatchDeleteRecord rd ->
                    w.ruleMatchDelete(rd.ruleMatchId());
            case SafepointRecord sr ->
                    w.safepoint(sr.sequenceNo(), sr.timestamp());

		default -> throw new IllegalArgumentException("Unexpected value: " + record);
        }
    }

    private record PageContextSnapshot(
            JournalRecord lastRecord,
            long currentPageBytes,
            long currentRecordCount) implements PageContext {
    }

	@Override
	public IndexStatus indexStatus() {
		CatalogIndex catalogStatus = CatalogIndex.build(catalogQueue);
		return new IndexStatus(catalogStatus.livePages(), catalogStatus.retiredPages());
	}
}
