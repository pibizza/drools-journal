# Design Journal (historical)

> No longer updated as of 2026-12-08. Epic branches were dropped; design
> changes now go to `DESIGN.md` and `adr/`.

### 2026-07-28 · §Implementation Status

The JMH benchmark suite was reworked to use realistic Drools workloads
rather than synthetic fact/rule combinations. Benchmarks now port three
scenarios from the upstream drools session benchmark suite (InsertOnly,
InsertNoFire, FireOnlyWithJoins) and compare a plain KieSession (PLAIN)
against a journalled session (JOURNAL) on the same workload.
AbstractSessionBenchmark wires DurableSessionOption + ChronicleJournalStorage
for the JOURNAL mode. Initial runs show ~190µs flat overhead per fireAllRules()
call regardless of rule count, pointing to safepoint write cost as the
dominant factor — under investigation.

### 2026-07-28 · §Storage Backends

ChronicleJournalStorage.safepoint() now skips the write and page roll when
the current page is empty (currentRecordCount == 0). The invariant is that a
page corresponds to exactly one fireAllRules() cycle: inserts and retracts go
to the current page, then fireAllRules() seals it with a safepoint and rolls.
If nothing was written since the last roll, there is no state to seal and
creating a new Chronicle queue is pure waste. This eliminates ~190µs of
Chronicle queue-open overhead from repeated fireAllRules() calls with no
intervening session changes, bringing JOURNAL mode within noise of a plain
KieSession on that workload.

### 2026-07-13 · §Storage Backends

Queue-per-page architecture implemented for Chronicle (#42). Each logical
page maps to its own Chronicle Queue directory (`page-{id}/`); a catalog
queue (`catalog/`) tracks page ordering via `pageCreated(int)` and
compaction metadata (`CompactionPrepareRecord`, `CompactionCommitRecord`).
The scanner reads the catalog first to build the live page list via
`CatalogIndex`, then chains through data queues sequentially.

Implementation confirmed the crash analysis from ADR-0002: catalog entries
are self-sealing — no safepoint correlation needed across streams. The
PREPARE/COMMIT protocol works unchanged; compaction metadata is simply
redirected from the data stream to the catalog.

SPI change: added `JournalStorage.isEmpty()`. The previous
`latestPosition() >= 0` check was incorrect for multi-queue — when the
active page queue is empty on reopen (safepoint triggered a roll), it
returned -1 even though earlier pages contain data.

Contract tests for mid-stream resume (`scan(fromPosition)` with non-zero
position) and compaction-records-in-scan were removed — no real backend
supports these. Mid-stream resume via cumulative record index is parked
as an idea for future implementation if needed.

### 2026-07-11 · §Storage Backends

Architecture decision: move from single-queue-with-embedded-page-IDs to
queue-per-page (Chronicle) / recording-per-page (Aeron). Each logical page
maps to its own Chronicle Queue directory or Aeron recording. A dedicated
catalog queue tracks page ordering via `PageCreated` and `PageMerged` entries;
the scanner reads the catalog first to build the live page index, then reads
data queues in that order. Physical page retirement becomes a first-class
operation: delete directory (Chronicle) or `purgeRecording()` (Aeron).

Snapshot-and-swap (rewrite entire journal into a fresh queue periodically) was
considered and rejected: it requires pause-the-world coordination incompatible
with Aeron's distributed model where remote subscribers replay recordings.

The existing PREPARE/COMMIT compaction protocol is retained — it is inherently
distributed-safe and maps to both backends. Simplification may follow once the
Aeron backend validates the design. See ADR-0002.

### 2026-07-05 · §Storage Backends

`ChronicleJournalStorage` implemented. Logical page IDs are embedded as the
first argument of every `ChronicleWriteOps` method call and stored verbatim in
the Chronicle Wire payload — they are entirely independent of Chronicle's own
file roll cycle (`RollCycle`). Chronicle is used as a flat append log; our page
concept is purely a data-layer construct. The scanner reads page IDs back via
`ChronicleRecordHandler`, which implements `ChronicleWriteOps` and captures the
`pageId` argument on each dispatch.

`ChronicleJournalStorage` carries no internal synchronization — by design,
identical to the plan's spec. This creates a known concurrency gap: the
compaction coordinator background thread and the session write thread both write
to the same `ExcerptAppender`, which Chronicle documents as not thread-safe.
External coordination (e.g. a `ReentrantLock` shared between session writes and
the compactor's write phase) is required before the compaction path is wired
up for the Chronicle backend. Logged as a follow-up; not blocking Phase 6 close
since `CompactionCoordinator` is not yet integrated with `ChronicleJournalStorage`.

### 2026-07-01 · §Storage Backends

`chronicle-queue 2026.4` (Apache 2.0) added as the OSS dependency for the
Chronicle backend module. Chronicle migrated from the `5.27ea*` early-access
series to a year-based release scheme during 2025; `2026.4` is the current
stable release and retains the same `MethodWriter`/`MethodReader` API surface
the backend plan was designed against. Version is pinned centrally in the
parent `dependencyManagement`; the `drools-journal-chronicle` module activates
it without a version override. This is the opening step of Phase 6.

### 2026-06-17 · §Compaction Protocol (CompactionCoordinator)

`CompactionCoordinator` promoted from static utility to lifecycle-managed class.
Constructor takes `(JournalStorage, Duration)`; `Duration.ZERO` disables the
background thread — the safe state for tests that drive `compact()` directly.
`start()` creates a single daemon thread named `drools-journal-compactor`;
`stop()` shuts it down with a 5-second grace period before forcing shutdown.

Session wiring: `JournalledSessionFactory.open()` gains a `Duration` overload;
the existing one-arg overload delegates with `DEFAULT_INTERVAL = 60s`. The
coordinator is started at open time and stopped in
`JournalledKieSession.dispose()` — callers are not involved in the
coordinator's lifecycle.

Task D3 complete. Issue #12 (CompactionCoordinator) fully implemented.

### 2026-05-26 · §Compaction Protocol (CompactionCoordinator)

Safepoint trigger settled: `JournalledKieSession.fireAllRules()` appends a
`SafepointRecord(sequenceNo++, currentTimeMillis())` after firing completes.
This is the sole safepoint write point — no timer, no caller-driven API.
Working memory is fully consistent at that point and it's already the flush
trigger RestoreEngine relies on.

Page concept settled: a page is the sequence of records between two consecutive
`SafepointRecord`s. Page ID = `String.valueOf(SafepointRecord.sequenceNo)`.
No `JournalStorage` SPI changes required — page boundaries fall out of the
safepoint mechanism for free.

Liveness tracking strategy: periodic full journal rescan (not incremental
decorator interception). `CompactionCoordinator` rescans on its background
thread at a configurable interval (default 60 s). No write-path interception;
the coordinator stays stateless between polls.

`InMemoryJournalStorage` made thread-safe (all methods `synchronized`;
`scan()` returns `List.copyOf()` snapshot) to support concurrent background
reads by the compactor.

Issue A (safepoint + thread-safety) complete. End-to-end restore tests added
to `JournalledKieSessionRestoreTest` — Session 1 inserts/fires, Session 2
opens on same storage and verifies working memory state and replay suppression.

### 2026-09-10 · §Compaction Protocol (CompactionCoordinator)

Two-tier catalog+data contract (issue #56) promoted from a Chronicle
implementation detail to the explicit `JournalStorage` contract: `scan()`
returns only live data pages in catalog order for both backends; compaction
records live in the catalog, never in data pages.

`CompactionCoordinator` split into two independent processes — merging
(scan liveness, write merged pages for sparse pages) and retirement
(physically delete pages the catalog marks as superseded) — each on its own
`ScheduledExecutorService` with its own independently configurable `Duration`
interval. They no longer share a thread or a cadence.

`IndexStatus` (drools-journal-api) is a new shared live/retired-page-id shape,
implemented by `InMemoryJournalStorage` (via `InMemoryMultiQueueScanner`) and
`ChronicleJournalStorage` (via `CatalogIndex`, which now tracks retired pages
explicitly). `CompactionCoordinator.runRetirementCycle()` now calls
`storage.indexStatus()` instead of `PageIndex.buildLivePageSet()`, which was
silently broken: it drove a cursor off `scan()` output, but compaction records
never appear there, so it always returned an empty retired-page set — the
scheduled auto-retirement path never actually retired anything. `PageIndex`/
`PageIndexCursor` removed as dead code.

Safepoint-sealing resolved as a non-issue rather than a design decision:
catalog replay is deterministic and independent of the data-page safepoint
sequence, so compaction commits apply immediately for both backends. The only
invariant that matters — compaction only ever targets already-sealed
(catalog-visible) pages — holds structurally, since `CompactionCoordinator`
only discovers candidates via `scan()`.

Known follow-up, not yet implemented: catalog replay has no way to know a page
has already been physically retired. `InMemoryMultiQueueScanner.build()` (and
likely `CatalogIndex` equivalently) re-resolves every historical
`PageRecord`/`CompactionCommitRecord` on every replay; once `retirePages()`
removes the underlying page, a second retirement cycle NPEs trying to resolve
it. Needs an explicit page-retired tombstone record written into the catalog
by `retirePages()` itself, so replay can skip already-retired pages instead of
looking them up. Deferred.

Known regression, not yet root-caused: `ChroniclePageRetirementIT` has 2
failing tests (compact then reopen loses surviving facts) introduced
somewhere in this round of changes.

### 2026-09-11 · §Compaction Protocol (CompactionCoordinator)

Retirement replay must derive live/retired classification purely from
`catalog.records`, never from which pages are still physically present.
`InMemoryJournalStorage.buildIndex()` was resolving each `PageRecord`'s id
against the physical journal while doing pure id-bookkeeping — once
`retirePages()` removed a page, a second `runRetirementCycle()` either
threw or silently dropped the surviving merged page from `livePageIds()`,
depending on how the physical lookup was guarded. Fixed by keeping
`buildIndex()` entirely in id-space: it never touches the journal, so
`IndexStatus` is a pure function of the catalog and repeated retirement
cycles are idempotent by construction. Physical resolution (id → `Page`)
stays isolated to `scan()`, downstream of classification.

Part of issue #56's retirement gap.


### 2026-11-24 · §Compaction Protocol (CompactionCoordinator)

The merge policy now depends on the durability mode. JOURNAL keeps the
sparsity rule: only contiguous runs of pages with `liveCount/totalCount < 0.30`
are merged. SNAPSHOT ignores sparsity and merges *every* sealed live page into
one merged page each cycle, so the journal collapses into a single snapshot
page followed by the active append page. That gives O(live-facts) restore
without a separate `SnapshotRecord` type: a snapshot is just a merged page
built by the existing PREPARE → WRITE → COMMIT protocol. Sealed pages always
form a contiguous journal prefix, so the merge can never reorder a modify-delta
chain. The active page is excluded by construction (liveness scans only sealed
pages), so the writer never pauses. The output is deliberately a single page
for now; size-bounded multi-page output and its atomicity design are #74.
"Retired" currently means logical retirement at COMMIT. Physical deletion is
not wired in production in either mode (#76), so DESIGN.md's Step 4 RETIRE
describes intent, not current behaviour.

Part of issue #64 (epic #38).

### 2026-12-08 · §Compaction Protocol (CompactionCoordinator)

A merged page can itself be merged again, and the index must retire it.
`InMemoryJournalStorage.buildIndex()` used to splice a compaction commit only
over pages logged since the previous commit, so a merged page from an earlier
cycle stayed live next to the page that replaced it and its facts would replay
twice. SNAPSHOT hits this from the second cycle. `buildIndex()` now keeps a
single live list and splices each commit over all of it, the same
set-membership splice as Chronicle's `CatalogIndex.spliceIntoIndex`. The
replaced-page ids come from a `Set.of(...)`, so retired-page order is not
stable across runs in either backend; nothing may depend on it.

Part of issue #75 (epic #38).

### 2026-12-08 · §Storage Backends

Page model settled in ADR-0005: one logical page = one physical page. A page
is one safepoint interval, closed only by a safepoint; the catalog and
`IndexStatus.livePageIds()` list only sealed pages; only `safepointOnly()` is
supported. This closes a question reopened several times since ADR-0001
(size-based rolling), ADR-0003 (three levels of page) and the 2026-09-04
"safepoints are the only page boundary" decision. Chronicle does not comply
yet: `roll()` writes `pageCreated` when it opens a page, so the open append
page appears in `livePageIds()` (#78). No data is affected today because
`scanLiveness()` drops the trailing open page. Multi-page support is deferred
to a future ADR.
