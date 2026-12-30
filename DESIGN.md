# drools-journal — Design Document

Upstream tracking issue: https://github.com/apache/incubator-kie-drools/issues/6682

**Original design spec:** [`specs/2026-04-09-original-design-spec.md`](specs/2026-04-09-original-design-spec.md)
(Mark Proctor, 2026-04-09). This document describes the current design; where the
two disagree, this document and the ADRs in `adr/` are authoritative.

## Purpose

`drools-journal` provides write-optimised, append-only session durability for Drools,
replacing the full-object-serialisation model of `drools-reliability`. Every session
mutation is captured as a small, typed `JournalRecord`; restore replays those records
in a single sequential pass with no random access and no separate index file.

---

## Module Structure

```
drools-journal/
  drools-journal-api/          ← JournalStorage SPI, record types, session config, strategy SPIs
  drools-journal-core/         ← session hooks, restore engine, compaction coordinator
  drools-journal-chronicle/    ← Chronicle Queue OSS implementation (single-host default)
  drools-journal-aeron/        ← Aeron Archive OSS implementation (distributed, SBE encoded)
  drools-journal-tests/        ← InMemoryJournalStorage + abstract SPI contract tests
```

Dependency chain: `core` → `api`; `chronicle` → `core`; `aeron` → `core`;
`tests` → all others (test scope).

---

## Record Hierarchy

```
JournalRecord (sealed interface)
├── InsertRecord            — fact birth (logical or non-logical); payload is EmbeddedPayload | ExternalRef
├── UpdateRecord            — full new state of a live fact (update() with no staged modify lambda); never a birth
├── RetractRecord           — fact retracted by factHandleId
├── ModifyRecord            — targeted property update via lambdaClassRef + params (compiler rewrite)
├── RuleMatchRecord         — rule activation fired; carries a journal-wide auto-incrementing id, packageName + ruleName, and the logical facts the firing justifies (justifiedFactHandleIds)
├── RuleMatchDeleteRecord   — a journaled fired match is no longer live: the engine deleted it, or it fired again (superseded)
├── SafepointRecord         — consistent checkpoint; always forces a page roll
├── CompactionPrepareRecord — begins four-step compaction protocol
└── CompactionCommitRecord  — commits merged page; source pages become safe to delete

Payload (sealed interface, used by InsertRecord)
├── EmbeddedPayload  — serialised bytes inline
└── ExternalRef      — typeName + dbKey pointing to external store
```

---

## SPI Contracts

### JournalStorage / JournalScanner

The write side is semantic — callers describe what happened, not how it is stored.
`JournalRecord` types are an internal concern of each implementation.

```java
interface JournalStorage {
    // Semantic write API
    long insert(long factHandleId, Payload payload);
    long insertLogical(long factHandleId, Payload payload, long justifyingRuleMatchId);
    long retract(long factHandleId);
    long modify(long factHandleId, String lambdaClassRef, byte[] params);
    long ruleMatch(long id, String packageName, String ruleName, long[] factHandleIds, long[] justifiedFactHandleIds);
    long ruleMatchDelete(long ruleMatchId);
    long compactionPrepare(String preparingPageId, String[] replacedPageIds);
    long compactionCommit(String mergedPageId, String[] replacedPageIds);
    void safepoint();                       // seals a page; sequence number is auto-managed

    // Read API
    JournalScanner scan(long fromPosition); // sequential scan for restore; exposes currentPageId()
    long latestPosition();
    void writeMergedPage(String pageId, List<JournalRecord> records);
    void close();                           // idempotent
}
```

### PageRollStrategy

Decides when to roll to a new physical page. Called after every append. Built-in
factories in `PageRollStrategies`: `SafepointOnly`, `SizeThreshold(n)`,
`CountThreshold(n)`, `Composite(strategies...)`. `SafepointRecord` always forces ROLL
regardless of strategy (enforced in core, not in the SPI). Only `SafepointOnly` is
supported: one logical page = one physical page (ADR-0005). The threshold strategies
stay in the API but are unsupported until multi-page support is designed.

### ObjectStorageStrategy

Decides per-fact whether to embed bytes inline (`EMBED`) or write an `ExternalRef`
(`EXTERNAL_REF`). Session-level default via `ObjectStorageMode` enum; overridable
per-object via `ObjectStorageStrategy` SPI.

### DurableSessionOption

`KieSessionConfiguration` option with fluent builder:

```java
DurableSessionOption.newSession()
    .withObjectStorage(ObjectStorageMode.EMBED)
    .withPageRollStrategy(PageRollStrategies.safepointOnly())
    .withJournalStorage(ChronicleJournalStorage.atPath("/var/drools/journal"))
```

---

## Session Lifecycle Hooks (core)

### Session wiring — JournalledRuntimeComponentFactory

`JournalledRuntimeComponentFactory` (SPI-registered, priority 1) intercepts
`createStatefulSession()`, `getAgendaFactory()`, and `getEntryPointFactory()`. When
`JournalStorage` is present in the `Environment`, it produces a `JournalledKieSession`
(extends `StatefulKnowledgeSessionImpl`) and wires in `JournalledAgendaFactory` and
`JournalledEntryPointFactory`. Context is passed via `Environment` under a fixed key —
avoiding KieSessionConfiguration changes that would create a wrong-direction dependency
(core → journal-api).

Public entry point: `JournalledSessionFactory.open(kbase, storage)` — the same call
works whether the journal is empty (fresh session) or contains prior state (restore).
A `Duration` overload controls the compaction interval (`Duration.ZERO` disables it).
`JournalStorage` lifecycle is owned by the caller; `dispose()` does not close it.

### JournalledNamedEntryPoint

Extends `NamedEntryPoint`. Overrides `createObjectStore()` to return a
`JournalledObjectStore`, and `updateHandle()` to prevent spurious `objectInserted` /
`objectDeleted` events during update (uses `super.removeHandle()` + `super.addHandle()`
so that `JournallingRuntimeEventListener` remains the sole write point for updates).

### JournalledObjectStore

Extends `IdentityObjectStore`. Overrides `addHandle()` and `removeHandle()` — these
events feed `JournallingRuntimeEventListener` via the `RuleRuntimeEventListener` path.

### JournallingRuntimeEventListener

Implements `RuleRuntimeEventListener`, `AgendaEventListener` and (kie-internal)
`RuleEventListener`. Created before a restore but attached to the session only after it,
so Rete re-propagation has no journal side-effects; the restore hands it, via
`resumeAfterRestore(restoredFactIds, lastFactId, restoredMatchIds, lastRuleMatchId)`, the
restored facts and the re-formed already-fired matches with their journal ids, and the
highest journaled fact and match ids so new ids never collide with restored ones. Handles `objectInserted` → `InsertRecord`,
`objectDeleted` → `RetractRecord`, `objectUpdated` → `UpdateRecord` with the full new state, or `ModifyRecord` when a modify is staged.
An insert is journaled as logical only when its fact handle carries a `JUSTIFIED`
`EqualityKey` (set by the TMS for `insertLogical`); a plain `insert()` from a consequence
is a stated fact. `currentActivationId` (set/cleared around each rule firing) names the
justifying match of a logical insert. `afterMatchFired` also records, from the match's TMS
logical dependencies, every logical fact the firing justifies — including a further
justification of an existing logical fact, which emits no `objectInserted`.

Fact ids: the journal owns them (invariant I3: one id, one fact, across restarts). Drools
fact handle ids are session-local — a restore re-inserts the surviving facts with fresh
handles — so they are never journaled. The listener maps each live fact's handle id to its
journal id, assigns new ids from its own counter, and translates every fact it journals
(insert, update, modify, retract, a match's `facts` and `justifies`). After a restore the
map is rebuilt from the restore's journal-id → new-handle map; it is never persisted. A fact
deleted by the consequence now running leaves the map only after `afterMatchFired`, which
still names it. A handle with no journal id is an error (`IllegalStateException`).

Match lifecycle: the listener maps each live fired `Match` (by identity) to the journal id
of its latest firing. Drools keeps the same `Match` object when a tuple fires again (a
modify that leaves it true) and creates a new one once the match is deleted. A re-firing
first writes a `RuleMatchDeleteRecord` for the previous id; `onDeleteMatch` — raised when
the tuple stops holding (modify, retract, a negated fact arriving), but not for an explicit
delete of a logical fact the match justified, nor for a modify of unwatched properties —
writes one for the current id. A match that never fired has no id and is ignored. Deaths
are reported during `fireAllRules`, so they fall in the same safepoint window as their cause.
Serialisation delegated to `JournalPayloadBuilder`, which also provides
`deserialize(Payload) → Object` for restore.

### JournalledAgenda

Extends `DefaultAgenda`. After each rule firing, appends `RuleMatchRecord` with an
auto-incrementing session-scoped `long` ID (`packageName` + `ruleName` + `factHandleIds`).
Resolves the `JournallingRuntimeEventListener` lazily on first event and calls
`setCurrentActivationId()` / `clearCurrentActivationId()` around each activation.

### ModifyLambdaRegistry

Session-scoped registry of `ModifyLambda` (`void apply(Object fact, Object[] params)`).
Populated at KieBase build time. `lookup()` throws `JournalSchemaEvolutionException`
on unresolved `lambdaClassRef`.

---

## Modify-as-Delta via DRL Precompiler (Phase 5)

`JournalDrlPrecompiler` transforms DRL text before `KieHelper.build()`, rewriting
`modify` blocks to emit `ModifyRecord`s instead of full object snapshots. Opt-in —
if the user skips the precompiler, the full-snapshot fallback works unchanged.

```java
ModifyLambdaRegistry registry = new ModifyLambdaRegistry();
String rewritten = JournalDrlPrecompiler.rewrite(originalDrl, registry, classLoader);
KieBase kbase = new KieHelper().addContent(rewritten, ResourceType.DRL).build();
JournalledKieSession session = JournalledSessionFactory.open(kbase, storage, registry, Duration.ZERO);
```

The precompiler parses the DRL via `DrlParser` (rule envelope) and `MvelParser`
(consequence body AST). For each `ModifyStatement`, it:
1. Extracts setter names and argument expressions from the AST
2. Creates a `MethodHandleModifyLambda` and registers it with a deterministic name
   (`Rule_{ruleName}_modify_{index}`)
3. Inserts a `journal.stageModify(...)` call before the modify block in the AST
4. Serializes the modified AST back via `PrintUtil.printNode()`

The `JournallingRuntimeEventListener` is set as a DRL global (`journal`).
`stageModify()` stages the lambda ref + params; `objectUpdated()` consumes
the staged data and writes a `ModifyRecord` instead of a full `UpdateRecord`.

On restore, `RestoreEngine` looks up the lambda via `ModifyLambdaRegistry` and
applies it to the surviving fact. Crash recovery: rerun the precompiler on the
same DRL — deterministic naming ensures identical registry population.

---

## Storage Backends

### Chronicle Queue (drools-journal-chronicle)

One Chronicle Queue instance per session directory. `ExcerptAppender` for writes,
`ExcerptTailer` for reads. Each page is its own queue directory; a new page is
opened only at a safepoint (ADR-0005). Records serialised via
`BytesMarshallable`. Multiple readers can scan concurrently.

| Metric | Value |
|--------|-------|
| Write latency | Sub-µs to 40 µs p99 |
| Throughput | 80M+ records/sec |
| Cross-machine | No (commercial only) |
| Best for | Single host, lowest latency |

### Aeron Archive (drools-journal-aeron)

Embedded `MediaDriver` in the writer JVM. `append()` publishes to a live Aeron
recording; `scan(fromPosition)` replays via Archive client by recording ID.
Records encoded/decoded with SBE (schema at `src/main/resources/sbe/journal-records.xml`
covering all 7 record types).

| Metric | Value |
|--------|-------|
| Write latency | ~29 µs round-trip |
| Throughput | 20M+ records/sec |
| Cross-machine | Yes — native UDP |
| Best for | Multi-host cluster |

### Contract Testing

All `JournalStorage` implementations are verified by extending
`JournalStorageContractTest` (in `drools-journal-tests`). The abstract class
covers position monotonicity, scan coverage, content fidelity, and close
idempotency. Chronicle and Aeron will add `ChronicleStorageContractTest` and
`AeronStorageContractTest` respectively in Phases 6–7.

---

## Restore Protocol (RestoreEngine)

Sequential single-pass scan — no random access, no separate index file:

| Phase | Action |
|-------|--------|
| 0 | Scan for `CompactionPrepareRecord` / `CompactionCommitRecord`; build page-state map: PREPARE-only → use original pages; PREPARE+COMMIT → use merged page |
| 1 | Sequential scan with safepoint buffering: records accumulated in a pending buffer, flushed only on `SafepointRecord`; trailing records after the last safepoint are discarded. Applies `InsertRecord`, `UpdateRecord` (replaces the state of a live fact; an update of a fact not alive is tolerated until compaction follows the lifecycle rule, #84), `RetractRecord`, `ModifyRecord` (registry lookup; throws `JournalSchemaEvolutionException` on unresolved `lambdaClassRef`; lambda application deferred to Phase 5), `RuleMatchRecord` (builds `firedMatches` indexed by ID), `RuleMatchDeleteRecord` (drops the match from `firedMatches` and the TMS links it justified), `SafepointRecord`; tracks the highest match id and the highest fact id seen (any record naming a fact, alive or dead) |
| 1.5 | Bulk Rete re-propagation of the surviving non-logical facts; builds `Map<Long, FactHandle> oldToNew` and a `ReplayFilter` from the fired matches translated to the new handle IDs (a match naming a fact not yet restored is left out) |
| 2 | Regeneration rounds: `fireAllRules(replayFilter)` re-forms the matches and rejects the already-fired ones — a rejected match is consumed like a fired one — caching their `Match` objects; then TMS wiring restores every recorded justification (the logical insert's justifier and each match's `justifiedFactHandleIds`) whose match has re-formed, via `TruthMaintenanceSystem.insertPositive()` (establishes JUSTIFIED `EqualityKey`; the same live match is wired once per fact). A logical fact wired for the first time enters `oldToNew`; if any did, the filter is retargeted and another round runs, so matches standing on logical facts (rule chaining) are rejected too |
| 3 | The restored facts (new handle id → journal id), the rejected matches and their journal ids, and the highest journaled fact and match ids, are handed to `JournallingRuntimeEventListener.resumeAfterRestore`. The `ReplayFilter` is **not** kept installed: it would suppress legitimate re-fires of the same tuple |

`RestoreEngine` is a pure data collector: `scan()` returns `ScanResult(survivingFacts,
firedMatches, pendingTmsLinks, firedMatchesById, lastRuleMatchId, lastFactId)`. All orchestration lives
in `JournalledRuntimeComponentFactory.restore()`, decomposed into
`insertNonLogicalFacts()`, `translate()`, `regenerateMatchObjects()`, `wireTms()`.

`ReplayFilter` is keyed on `(packageName, ruleName, long[] factHandleIds)` via a private
`MatchKey` record using `Arrays.equals` / `Arrays.hashCode` for correct array equality.
It maps each key to the journal id of the fired match and records every rejected `Match`
with that id.

**Rollback:** an unsealed page is never restored (ADR-0006). The storage never lists it:
the catalog holds only sealed pages, and every session starts on a fresh page
(`JournalStorage.discardUnsealed()`). `RestoreEngine` checks again by discarding records
after the last `SafepointRecord`. Worst-case data loss is the work since the last
`fireAllRules()`.

---

## Compaction Protocol (CompactionCoordinator)

**Safepoint trigger:** `JournalledKieSession.fireAllRules()` appends
`SafepointRecord(sequenceNo++, currentTimeMillis())` after firing completes —
working memory is fully consistent at that point. This is the sole safepoint
write point.

**Page definition:** one safepoint interval — a page is closed only by a
safepoint, and the catalog lists it only once sealed (ADR-0005). Each page is assigned a stable
ID by the storage implementation at **creation time** — not derived from
`SafepointRecord.sequenceNo`. `SafepointRecord` always forces a page roll, so
a physical page never crosses a safepoint boundary; all records on a page
belong to exactly one safepoint interval. `JournalScanner.currentPageId()`
exposes the current physical page ID to all readers (coordinator, restore
engine). `SafepointRecord.sequenceNo` is a pure consistency counter, not a
page ID. See ADR-0001.

**Liveness tracking:** `CompactionCoordinator` performs a periodic full journal
rescan (not write-path interception) on a daemon background thread
(`drools-journal-compactor`) at a configurable interval (default 60 s).
The coordinator is stateless between polls. Tracks `pageId → (liveCount,
totalCount)`. A fact's live records — its insert and any modify deltas —
each count toward `liveCount` on whichever page they occupy; a retract
reverses that fact's live contribution on *every* such page. (`UpdateRecord`
is not yet counted — #84.) When
`liveCount / totalCount < 0.30`, the page becomes a compaction candidate.
Only *contiguous* runs of candidate pages are merged together — pages
separated by a still-live page are never merged. The merged page occupies a
single slot in the journal, so collapsing records across a live gap would
reorder a fact's modify-delta chain on restore. A lone candidate with no
sparse neighbour is left until an adjacent page also goes sparse.

**Fact lifecycle rule (#84):** a merged page drops a fact's records if and only
if the fact's birth (`InsertRecord`) and death (`RetractRecord`) are both inside
the run. Every other fact record in the run — `InsertRecord`, `UpdateRecord`,
`ModifyRecord`, `RetractRecord` — is carried in original order; nothing outside
the run is consulted. A retract of a fact born before the run is carried
(dropping it would revive the fact on restore); an insert of a fact retracted
after the run is carried (dropping it would orphan that retract). Matches still
follow the rule below until #85.

**Rule-match liveness:** a merged page preserves every live `RuleMatchRecord`
and drops a match once the engine deleted it (`RuleMatchDeleteRecord`) or any
referenced fact is retracted (the match tuple can then never re-form). This
keeps the restore "already-fired" set intact — so a surviving fact's rule does
not re-fire on restore — and preserves the justifying match for any live
logical fact so its TMS dependency can be rewired. Matches are carried in
original journal order alongside the facts' records. A
`RuleMatchDeleteRecord` is carried only when its match lies in a page outside
the merged run (dropping it would revive that match on restore); otherwise both
go. Match and match-delete records count as overhead (`totalCount` only).

**Session lifecycle:** `JournalledSessionFactory.open(kbase, storage, Duration)`
creates and starts the coordinator; the one-arg overload delegates with
`DEFAULT_INTERVAL = 60s`. `Duration.ZERO` disables the background thread — the
safe state for tests that drive `compact()` directly. `JournalledKieSession
.dispose()` stops the coordinator (5-second grace period, then forced shutdown).
`JournalStorage` lifecycle remains the caller's responsibility.

Four-step atomic protocol — writer never pauses:

```
Step 1 — PREPARE:  append CompactionPrepareRecord { Pm_id, replacedPageIds: [P1, P2] }
Step 2 — WRITE:    read P1 + P2 → write merged page Pm (every fact record whose lifecycle is not closed inside the run — inserts, updates, modify deltas, retracts — plus every still-live RuleMatchRecord and each RuleMatchDeleteRecord whose match lies outside the run, in order, + trailing SafepointRecord)
Step 3 — COMMIT:   append CompactionCommitRecord { Pm_id, replacedPageIds: [P1, P2] }
Step 4 — RETIRE:   lazily delete P1, P2 (correctness does not depend on this completing)
```

**Crash recovery:** PREPARE-only → ignore Pm, restore from originals.
COMMIT present → Pm is canonical regardless of whether P1/P2 are still on disk.
Concurrent compactions on distinct page pairs are supported.

---

## Key Decisions

| Decision | Choice | Reason |
|----------|--------|--------|
| Journal vs database | Journal | Sequential writes, modify-as-delta, no read-modify-write |
| New module vs extend StorageManager | New module | `Storage<K,V>` is wrong abstraction for append-only |
| Modify capture | Compiler-driven + full-snapshot fallback | No proxy overhead; no API change |
| Page boundary | Safepoint only (ADR-0005); pluggable strategy kept in API, unsupported | One page = one safepoint interval; multi-page deferred |
| Page ID scheme | Assigned by storage at page-creation time; exposed via `JournalScanner.currentPageId()` | Page IDs independent of safepoint sequence (ADR-0001) |
| Object storage | Session default + per-object strategy override | Flexibility without domain model pollution |
| Compaction threading | Separate thread/JVM, fully non-blocking | Writer never pauses |
| Page index | Derived on restore by sequential scan using physical page IDs | No ongoing write overhead |
| TMS reconstruction | Surrogate ID on RuleMatchRecord | Compact, causal, no side effects |
| Storage library | Chronicle Queue (default), Aeron Archive (distributed) | Latency + Apache 2.0 |
| Compaction atomicity | Four-step PREPARE/COMMIT via journal appends | No filesystem rename tricks; works for both backends |

---

## Implementation Status

| Phase | Scope | Status |
|-------|-------|--------|
| 1 — Maven setup | Parent + 5 child POMs | ✅ Complete |
| 2 — API | JournalRecord hierarchy, all SPIs, DurableSessionOption | ✅ Complete |
| 3 — Test infra | InMemoryJournalStorage/Scanner, SPI contract tests | ✅ Complete |
| 4a — Core (runtime hooks) | JournalledNamedEntryPoint, JournalledAgenda, JournallingRuntimeEventListener, JournalledSessionFactory | ✅ Complete |
| 4b — Core (restore) | RestoreEngine, ReplayFilter, TMS wiring | ✅ Complete |
| 4c — Core (compaction) | CompactionCoordinator | ✅ Complete |
| 5 — DRL precompiler | DRL `modify` → `ModifyRecord` via standalone `JournalDrlPrecompiler` | ✅ Complete |
| 6 — Chronicle backend | ChronicleJournalStorage, multi-queue scanner, catalog index | ✅ Complete |
| 7 — Aeron backend | SBE schema + AeronJournalStorage/Scanner | ⬜ Pending |
| 8 — Integration tests | End-to-end durability, TMS, compaction, schema evolution | ⬜ Pending |

---

## Out of Scope (v1)

- Schema evolution / migration tooling for renamed `lambdaClassRef`
- Encryption of journal pages
- Session replication / active-active clustering
- Streaming restore
- Multi-entry-point cross-ordering guarantees
