> **Original design spec — verbatim copy, do not edit.**
>
> - **Author:** Mark Proctor (`mdproctor`)
> - **Source:** https://gist.github.com/mdproctor/a9cbc49fa6ef9ca73c824ab1f59402d4 (`DroolsJournal.md`, created 2026-04-09)
> - **Copied into the repo:** 2026-12-15, so it no longer has to be hunted down.
>
> This is the founding design of drools-journal. Later decisions refine or
> override parts of it; when they disagree, the ADRs win:
>
> - **Page boundaries (§3.5, §4.4, §9.4):** the spec allows size/count rolls yet
>   claims "every page boundary is a `SafepointRecord`". That only holds with
>   `SafepointOnly`. Settled by [ADR-0005](../adr/0005-one-logical-page-equals-one-physical-page.md):
>   one logical page = one physical page.
> - **Rollback to safepoint (§3.5, §8.2):** kept and made an explicit invariant
>   by [ADR-0006](../adr/0006-unsealed-pages-are-never-restored.md): an unsealed
>   page is never restored.
> - **Chronicle layout (§6.2):** one queue per session was replaced by one queue
>   per page plus a catalog ([ADR-0002](../adr/0002-queue-per-page-with-catalog-ordering.md)).
> - **Sparseness tracking (§7.1):** the writer-side live-count map became a
>   periodic liveness scan in `CompactionCoordinator`.

---

# Drools Journal — Durable Session Design Spec

**Date:** 2026-04-09  
**Author:** Mark Proctor  
**Status:** Draft — awaiting implementation plan

---

## 1. Problem Statement

`drools-reliability` gives Drools stateful sessions the ability to survive JVM restarts using a
key-value store backend (Infinispan, H2 MVStore). The approach works but has fundamental
performance constraints: every fact insert or modify requires writing the full serialised object
into the store, and the store's random-access semantics add overhead on every operation.

The goal of this design is a **write-optimised durable extension** — a journal — that allows a
`KieSession` to survive JVM restarts with significantly lower write overhead by:

- Appending small, structured records rather than serialising full objects
- Capturing object modifications as lambdas + their parameters rather than full object snapshots
- Organising the log into compactable pages
- Keeping the write path append-only (no in-place updates, no random seeks)
- Allowing compaction to run in a separate thread or JVM without blocking the writer

This is a **new module** (`drools-journal`), parallel to `drools-reliability`. The existing
DB-backed reliability module is unchanged.

---

## 2. Module Structure

```
drools-journal/
  drools-journal-api/          # JournalStorage SPI, record types, session config, strategy SPIs
  drools-journal-core/         # Session integration: entry point, agenda, compiler hooks, restore
  drools-journal-chronicle/    # Chronicle Queue implementation (default, single-host)
  drools-journal-aeron/        # Aeron Archive implementation (distributed, multi-host)
  drools-journal-tests/        # Integration and correctness tests
```

### Module responsibilities

| Module                     | Responsibility                                               |
| -------------------------- | ------------------------------------------------------------ |
| `drools-journal-api`       | `JournalStorage` SPI, `JournalRecord` sealed hierarchy, `PageRollStrategy` SPI, `ObjectStorageStrategy` SPI, `DurableSessionOption` |
| `drools-journal-core`      | `JournalledNamedEntryPoint`, `JournalledAgenda`, `ReplayFilter`, `ModifyLambdaRegistry`, restore engine, compaction coordinator |
| `drools-journal-chronicle` | `ChronicleJournalStorage` — Chronicle Queue backed, single-machine |
| `drools-journal-aeron`     | `AeronJournalStorage` — Aeron Archive backed, distributed    |
| `drools-journal-tests`     | Shared test infrastructure, correctness and crash-safety tests |

---

## 3. Journal Record Types

The journal is an ordered sequence of typed records written as an append-only log. Records form
a sealed interface hierarchy:

```
JournalRecord (sealed)
  ├── InsertRecord
  ├── RetractRecord
  ├── ModifyRecord
  ├── RuleMatchRecord
  ├── SafepointRecord
  ├── CompactionPrepareRecord
  └── CompactionCommitRecord
```

### 3.1 InsertRecord

Written when a fact is inserted into the session.

| Field                   | Type                               | Notes                                                        |
| ----------------------- | ---------------------------------- | ------------------------------------------------------------ |
| `factHandleId`          | `long`                             | Stable identity of the FactHandle within the session         |
| `logical`               | `boolean`                          | `true` if inserted via `insertLogical()`                     |
| `justifyingRuleMatchId` | `long`                             | ID of the `RuleMatchRecord` that caused this logical insert; `-1` if `logical = false` |
| `payload`               | `EmbeddedPayload` OR `ExternalRef` | Object data inline, or a reference to an external store      |

**`EmbeddedPayload`:** serialised object bytes.  
**`ExternalRef`:** `{ typeName: String, dbKey: String }` — object lives in an external DB; the
journal holds only the key.

The choice between embedded and external is made per-object by the `ObjectStorageStrategy` (see §6.3).

### 3.2 RetractRecord

Written when a fact is retracted.

| Field          | Type   |
| -------------- | ------ |
| `factHandleId` | `long` |

### 3.3 ModifyRecord

Written when a DRL `modify` block executes in durable mode. Records the *change* rather than the
full updated object — this is the primary write-efficiency gain over the DB-backed approach.

| Field            | Type     | Notes                                                        |
| ---------------- | -------- | ------------------------------------------------------------ |
| `factHandleId`   | `long`   | Fact being modified                                          |
| `lambdaClassRef` | `String` | Deterministic name of the compiler-generated lambda class, e.g. `Rule_MyRule_modify_0` |
| `parameters`     | `byte[]` | Serialised values of each property being assigned            |

Plain Java `update()` calls (outside a DRL `modify` block) fall back to writing a full
`InsertRecord` with the new object state as payload. No `ModifyRecord` is emitted.

### 3.4 RuleMatchRecord

Written when a rule activation fires.

| Field           | Type     | Notes                                                        |
| --------------- | -------- | ------------------------------------------------------------ |
| `id`            | `long`   | Auto-incrementing session-scoped counter; assigned at write time |
| `ruleName`      | `String` | Name of the rule that fired                                  |
| `factHandleIds` | `long[]` | The tuple of fact handle IDs that matched the rule's conditions |

The `id` field is the surrogate key used by logical `InsertRecord`s to reference their
justifying activation. The counter is a single session-scoped `AtomicLong`.

### 3.5 SafepointRecord

Marks a consistent checkpoint. A rollback on restore discards all records written after the
most recent `SafepointRecord`.

| Field        | Type              |
| ------------ | ----------------- |
| `sequenceNo` | `long`            |
| `timestamp`  | `long` (epoch ms) |

A `SafepointRecord` always causes a page roll (see §4.4), ensuring every page boundary
is a consistent checkpoint.

### 3.6 CompactionPrepareRecord

Written by the compactor before it begins writing a merged page. This is the first step of the
atomic compaction protocol (see §7).

| Field             | Type       |
| ----------------- | ---------- |
| `preparingPageId` | `String`   |
| `replacedPageIds` | `String[]` |

### 3.7 CompactionCommitRecord

Written by the compactor after the merged page is fully written to disk. This is the commit
point of the atomic compaction protocol.

| Field             | Type       |
| ----------------- | ---------- |
| `mergedPageId`    | `String`   |
| `replacedPageIds` | `String[]` |

---

## 4. Session Integration

The journal hooks into the Drools session lifecycle via the same extension points used by
`drools-reliability`, but with a write-optimised, append-only path.

### 4.1 DurableSessionOption

New `KieSessionConfiguration` option that activates journal mode:

```java
DurableSessionOption.newSession()
    .withObjectStorage(ObjectStorageMode.EMBED)          // default: embed all objects
    .withPageRollStrategy(PageRollStrategies.safepointOnly())
    .withJournalStorage(ChronicleJournalStorage.atPath("/var/drools/journal"))
```

`ObjectStorageMode` sets the session-level default. A per-object `ObjectStorageStrategy` (§6.3)
can override this for individual types.

### 4.2 JournalledNamedEntryPoint

Extends `NamedEntryPoint`. Intercepts all fact operations and appends journal records before
delegating to the normal Rete propagation path.

| Override                 | Journal action                                               |
| ------------------------ | ------------------------------------------------------------ |
| `insert(object)`         | Append `InsertRecord(logical=false)`                         |
| `insertLogical(object)`  | Append `InsertRecord(logical=true, justifyingRuleMatchId=currentActivationId)` where `currentActivationId` is the `id` of the most recently written `RuleMatchRecord`, held in thread-local state by `JournalledAgenda` (see §4.3) |
| `retract(handle)`        | Append `RetractRecord`                                       |
| `update(handle, object)` | Append `InsertRecord` (full object snapshot fallback)        |
| DRL `modify` block       | Append `ModifyRecord` via `ModifyLambdaRegistry`; `update()` is also called to notify Rete, but this does NOT emit a second `InsertRecord` |

### 4.3 JournalledAgenda

Extends `DefaultAgenda`. After each rule activation fires, appends a `RuleMatchRecord` before
selecting the next activation. The `id` assigned to the record is stored in thread-local state so
that any `insertLogical()` called during the same activation's RHS execution can reference it.

On restore, wraps the agenda with a `ReplayFilter` that suppresses any activation whose
`(ruleName, factHandleIds[])` tuple already appears in the already-fired set rebuilt during
restore.

### 4.4 PageRollStrategy SPI

Called after every append. If it returns `ROLL`, the current page is sealed and a new one started.
A `SafepointRecord` always forces a roll regardless of the strategy's decision.

Built-in implementations:

| Strategy                   | Behaviour                                         |
| -------------------------- | ------------------------------------------------- |
| `SafepointOnly`            | Roll only on explicit safepoint (default)         |
| `SizeThreshold(n)`         | Roll when current page exceeds n bytes            |
| `CountThreshold(n)`        | Roll every n records                              |
| `Composite(strategies...)` | Roll when any constituent strategy returns `ROLL` |

### 4.5 ObjectStorageStrategy SPI

Called on every `insert()` and `update()` to decide whether to embed the object in the journal
or store an `ExternalRef`.

```java
interface ObjectStorageStrategy {
    StorageDecision decide(Object fact, FactHandle handle);
    // Returns EMBED or EXTERNAL_REF
}
```

The session-level `ObjectStorageMode` is the default. Per-object strategies override it. This
mirrors the existing `JPAPlaceholderResolverStrategy` in `drools-reliability`.

---

## 5. Modify-as-Lambda Compiler Rewrite

When `DurableSessionOption` is active, the DRL compiler transforms every `modify` block in a
rule's RHS into a journal-aware form. This is a **compile-time rewrite** — plain Java `update()`
calls are unaffected and fall back to full object snapshots.

### 5.1 Compiler output (normal mode)

```java
// DRL: modify(person) { setAge(newAge), setName(newName) }
person.setAge(newAge);
person.setName(newName);
update(person);
```

### 5.2 Compiler output (durable mode)

```java
person.setAge(newAge);
person.setName(newName);
journal.appendModify(
    factHandle,
    "Rule_MyRule_modify_0",           // stable, deterministic lambda class ref
    new Object[]{ newAge, newName }    // serialised property values only
);
update(person);  // Rete notification — does NOT emit a second InsertRecord
```

### 5.3 Lambda class naming

Lambda class references are deterministic strings derived from rule name + modify block index
within that rule: `Rule_{ruleName}_modify_{index}`. They are stable across JVM restarts as long
as the rule has not changed.

### 5.4 ModifyLambdaRegistry

A session-scoped registry populated at `KieBase` build time. Every rule's `modify` blocks
register their lambda ref and the types of each parameter. On restore, `ModifyRecord` replay
looks up the lambda and applies it directly to the fact object in working memory without
re-propagating through Rete.

```java
ModifyLambda lambda = ModifyLambdaRegistry.lookup(record.lambdaClassRef);
lambda.apply(factHandle.getObject(), deserialise(record.parameters));
// no update() — fact already in working memory; Rete state rebuilt by RuleMatchRecords
```

### 5.5 Schema evolution

If a `lambdaClassRef` in the journal cannot be resolved (the rule was renamed or deleted since
the journal was written), restore throws `JournalSchemaEvolutionException` with the unresolved
reference in the message. Schema evolution tooling is out of scope for v1 but the failure mode
is explicit rather than silent.

---

## 6. JournalStorage SPI and Implementations

### 6.1 JournalStorage SPI

```java
interface JournalStorage {
    long append(ByteBuffer record);           // returns durable position
    JournalScanner scan(long fromPosition);   // sequential scan for restore
    long latestPosition();
    void close();
}

interface JournalScanner extends Iterator<JournalRecord> {
    long position();   // position of the record just returned
}
```

Position semantics are normalised across implementations: a position is a monotonically
increasing `long` that can be used as `fromPosition` in a subsequent `scan()` call. Chronicle
Queue's record-index positions and Aeron Archive's byte-offset positions are both mapped to this
contract by a thin shim in each implementation.

### 6.2 Chronicle Queue Implementation (`drools-journal-chronicle`)

**Selected as the default implementation** for single-host deployments. See §9 (Decision Log)
for full rationale and alternatives considered.

| Property              | Value                                                        |
| --------------------- | ------------------------------------------------------------ |
| Storage model         | Memory-mapped append-only files                              |
| Crash safety          | Atomic EOF marker per segment — no partial-write corruption  |
| Multi-JVM (same host) | Native via shared memory-mapped files                        |
| Write latency         | 14–40 µs p99                                                 |
| Throughput            | 80M+ records/sec                                             |
| Cross-machine         | Not supported in OSS — requires Chronicle Enterprise (commercial) |
| Licence               | Apache 2.0                                                   |

**Mapping to the SPI:**

- One Chronicle Queue per session at the configured directory path
- Chronicle's roll cycle (daily/hourly/size-based) implements physical page boundaries; the
  `PageRollStrategy` SPI controls when a roll is triggered by wrapping Chronicle's `RollCycle`
- Records are serialised via Chronicle's `BytesMarshallable` (binary, low-overhead)
- Chronicle's built-in sequence counter maps directly to the `RuleMatchRecord.id` counter —
  no separate tracking needed

**Limitation:** cannot use network filesystems (NFS, AFS, SAN) due to memory-mapping
requirements. Compaction must run on the same host as the writer.

### 6.3 Aeron Archive Implementation (`drools-journal-aeron`)

**Selected as the distributed alternative** for multi-host deployments.

| Property              | Value                                                        |
| --------------------- | ------------------------------------------------------------ |
| Storage model         | Append-only segment files via Aeron Transport (UDP)          |
| Crash safety          | Append-only segments; safe resume after crash                |
| Multi-JVM (same host) | Single writer per directory; multiple readers via Archive client |
| Write latency         | ~29 µs round-trip                                            |
| Throughput            | 20M+ records/sec                                             |
| Cross-machine         | Yes — native UDP unicast/multicast, Archive replication across hosts |
| Licence               | Apache 2.0                                                   |

**Mapping to the SPI:**

- MediaDriver can run embedded in the writer JVM
- `append()` maps to a live Aeron recording publication
- `scan()` maps to Aeron Archive replay by recording ID
- Record format uses SBE (Simple Binary Encoding) — schema defined in XML, code-generated
  encoders/decoders; stricter than Chronicle Wire but zero-copy and explicitly versioned

**Use when:** the compaction process runs on a different host, or the session state must be
replicated across machines.

### 6.4 Implementation Comparison

| Dimension                 | Chronicle Queue OSS                | Aeron Archive OSS                          |
| ------------------------- | ---------------------------------- | ------------------------------------------ |
| **Write latency**         | Sub-µs to 40 µs p99                | ~29 µs round-trip                          |
| **Throughput**            | 80M+ records/sec                   | 20M+ records/sec                           |
| **Crash safety**          | Atomic EOF marker per segment      | Append-only; safe resume after crash       |
| **Multi-JVM (same host)** | Native shared memory-mapped files  | Single writer; multiple readers via client |
| **Cross-machine (OSS)**   | No                                 | Yes — native UDP                           |
| **Embeddability**         | Fully embedded, no server          | MediaDriver embeddable in-JVM              |
| **Dependency weight**     | ~1.3MB + Chronicle ecosystem       | Lighter                                    |
| **Record format API**     | `BytesMarshallable` — low ceremony | SBE XML schema — explicit, versioned       |
| **Segment rolling**       | Time or size, automatic, atomic    | Fixed-size segments, explicit management   |
| **Sequential restore**    | Highly optimised ExcerptTailer     | Full line-rate replay                      |
| **Best for**              | Single host, lowest latency        | Multi-host cluster, distributed compaction |

### 6.5 In-Memory Test Implementation

`InMemoryJournalStorage` (in `drools-journal-tests`) provides a non-durable, in-process
implementation for unit and integration testing. No files written, no Chronicle or Aeron
dependency required in test scope.

---

## 7. Compaction Protocol

Compaction merges sparse pages into a single denser page, recovering disk space and keeping
restore scan times bounded. It runs in a **separate thread or JVM** and is fully non-blocking
to the writer. The protocol guarantees that a restoring JVM reads consistently regardless of
where in the compaction process the compactor is.

### 7.1 Sparseness Tracking

The writer maintains an in-memory map: `pageId → liveEntryCount`. This map is updated as
records are written:

- `InsertRecord` written → increment `liveEntryCount` for current page
- `RetractRecord` written → decrement `liveEntryCount` for the page that holds the corresponding
  `InsertRecord`
- `ModifyRecord` written → decrement `liveEntryCount` for the page holding the previous
  `ModifyRecord` (or the original `InsertRecord` if no prior modify exists) for that
  `factHandleId`; increment for current page
- `RuleMatchRecord` written → increment for current page; decremented when all logical facts
  it justifies are retracted

When `liveEntryCount / totalEntryCount` for a page drops below a configurable threshold
(default 30%), the page is a compaction candidate.

**This map is not persisted.** It is rebuilt cheaply during restore by scanning all pages
sequentially. There is no separate index file.

### 7.2 Four-Step Atomic Protocol

```
Step 1 — PREPARE
  Compactor appends CompactionPrepareRecord { Pm_id, replacedPageIds: [P1, P2] }
  to the active journal. Single atomic append.
  From this point, any restoring JVM knows: Pm is pending, P1 and P2 are still canonical.

Step 2 — WRITE MERGED PAGE
  Compactor reads P1 and P2, writes merged page Pm containing only live entries.
  The writer JVM continues appending to the active journal throughout.
  This step can take time — no writer blocking occurs.
  A restore that starts here: sees PREPARE, no COMMIT → reads P1 + P2, ignores Pm.

Step 3 — COMMIT
  Compactor appends CompactionCommitRecord { Pm_id, replacedPageIds: [P1, P2] }
  to the active journal. Single atomic append.
  From this point, Pm is canonical. P1 and P2 are retired.

Step 4 — RETIRE (lazy cleanup)
  Compactor deletes P1 and P2 from disk.
  Correctness does not depend on this completing — a restore after COMMIT reads Pm
  whether or not P1/P2 still exist on disk.
```

### 7.3 Consistency Guarantee — All Scenarios

| Restore starts during...                      | Records visible to restore        | Reads                                 |
| --------------------------------------------- | --------------------------------- | ------------------------------------- |
| Before Step 1                                 | No compaction records             | P1 + P2                               |
| Step 1 (writing PREPARE)                      | PREPARE or nothing                | P1 + P2 (Pm ignored)                  |
| Step 2 (writing Pm)                           | PREPARE, no COMMIT                | P1 + P2 (Pm ignored)                  |
| Step 3 (writing COMMIT)                       | PREPARE + COMMIT, or just PREPARE | Pm, or P1 + P2 — both consistent      |
| Step 4 / after (P1/P2 still on disk)          | PREPARE + COMMIT                  | Pm only                               |
| Step 4 / after (P1/P2 deleted)                | PREPARE + COMMIT                  | Pm only                               |
| Compactor crashes mid-Step 2                  | PREPARE, no COMMIT                | P1 + P2 (orphaned partial Pm ignored) |
| Compactor crashes after COMMIT, before Step 4 | PREPARE + COMMIT                  | Pm (P1/P2 ignored even if on disk)    |

### 7.4 What Counts as Live During Compaction

| Record type       | Live if...                                                   |
| ----------------- | ------------------------------------------------------------ |
| `InsertRecord`    | No subsequent `RetractRecord` exists for that `factHandleId` |
| `ModifyRecord`    | Only the most recent `ModifyRecord` per `factHandleId` is live |
| `RuleMatchRecord` | At least one logical `InsertRecord` references its `id`; unconditional matches can be discarded once all their logical facts are retracted |
| `SafepointRecord` | The most recent one within the compacted page range is preserved |

### 7.5 Multiple Concurrent Compactions

Multiple compaction operations can run concurrently (different page pairs). Each has its own
`PREPARE`/`COMMIT` pair with distinct page IDs. The restore builds a map covering all of them
and applies each independently.

---

## 8. Restore Protocol

Restore is a **sequential single-pass scan** optimised for bulk throughput. No random access,
no separate index file.

### 8.1 Steps

```
Phase 0 — Build compaction state map
  Make a single pass over the active journal collecting all
  CompactionPrepareRecords and CompactionCommitRecords.
  Build page state map:
    PREPARE only        → Pm = candidate (skip), P1/P2 = canonical
    PREPARE + COMMIT    → Pm = canonical, P1/P2 = retired (skip even if on disk)

Phase 1 — Sequential page scan
  Scan all non-retired pages in sequence order using the compaction state map.
  For each record:

  InsertRecord (logical=false)
    → session.insert(deserialise(payload))  or  externalStore.fetch(externalRef)

  InsertRecord (logical=true)
    → session.insert(payload)
    → defer TMS wiring: add { factHandleId, justifyingRuleMatchId } to pendingTmsLinks

  RetractRecord
    → session.retract(factHandleId)

  ModifyRecord
    → lambda = ModifyLambdaRegistry.lookup(lambdaClassRef)
    → lambda.apply(factHandle.getObject(), deserialise(parameters))
    (no update() call — object is mutated directly in the object store;
     Rete is not notified per-modify during restore; see Phase 1.5 below)

  RuleMatchRecord
    → store in firedMatches map: { id → Activation }
    → add (ruleName, factHandleIds[]) to already-fired set

  SafepointRecord
    → record as last known consistent checkpoint

  CompactionPrepareRecord / CompactionCommitRecord
    → handled in Phase 0, ignored here

Phase 1.5 — Bulk Rete re-propagation
  All facts are now in their final state in the object store (initial inserts applied,
  all modifications applied in sequence, retracts applied).
  Trigger a single bulk re-propagation: all surviving facts are propagated through the
  Rete network. This is equivalent to drools-reliability's STORES_ONLY re-propagation
  step. Individual update() calls per ModifyRecord are NOT made during restore — the
  bulk re-propagation evaluates all constraints against each fact's final state.

Phase 2 — Wire TMS
  For each entry in pendingTmsLinks:
    activation = firedMatches.get(justifyingRuleMatchId)
    tms.restoreLogicalDependency(factHandle, activation)

Phase 3 — Install replay filter
  Install already-fired set into ReplayFilter on the agenda.
  Session is now live — fireAllRules() continues from where it left off,
  suppressing already-fired matches and processing new ones normally.
```

### 8.2 Rollback to Safepoint

If the final page is incomplete (partial write before crash), all records after the last
`SafepointRecord` are discarded and the session is restored to that checkpoint. Since
`SafepointRecord` always forces a page roll, the worst-case data loss is one page of events
since the last safepoint.

### 8.3 Schema Evolution Failure Mode

If a `ModifyRecord`'s `lambdaClassRef` cannot be resolved (the rule was changed or deleted since
the journal was written), restore throws `JournalSchemaEvolutionException` with the unresolved
reference. Schema migration tooling is out of scope for v1.

---

## 9. Decision Log

This section records every significant design decision made, the options considered, and the
rationale for the choice made. It is intended to be a complete and permanent record so that
future contributors understand not just what was decided but why.

---

### 9.1 Journal vs Database (Fundamental Architecture)

**Decision:** Use an append-only journal rather than a key-value / relational database as the
persistence layer.

**Options considered:**

- **Database (status quo — `drools-reliability`):** Each fact insert or modify writes the full
  serialised object into a key-value store (Infinispan or H2 MVStore). On restore the full
  object graph is loaded. Simple to reason about but requires random-access writes (update in
  place) which adds overhead on every operation and requires a full serialisation of each
  modified object.

- **Append-only journal (chosen):** Write small, typed records in sequence. Modifications are
  captured as lambdas + parameters rather than full object snapshots. Pages are append-only;
  there are no in-place updates. This is fundamentally more write-efficient because:
  - Individual appends are sequential (OS and hardware optimise sequential writes heavily)
  - `ModifyRecord` captures only the changed values, not the full object
  - No read-modify-write cycle on modify — just append
  - Memory-mapped append-only files (Chronicle Queue) achieve sub-microsecond write latency

**Choice:** Journal. The performance case is clear. The additional complexity (compaction,
restore protocol) is a one-time design cost.

---

### 9.2 New Module vs Extending StorageManager SPI

**Decision:** A new top-level module `drools-journal`, not an extension of `drools-reliability`'s
`StorageManager` SPI.

**Options considered:**

- **Extend `StorageManager`:** The existing SPI is `Storage<K,V>` — a key-value contract. A
  journal is append-only; it has no natural key per record (records are identified by position,
  not a business key). Forcing a journal into `Storage<K,V>` would require a shim that defeats
  the journal's write-efficiency (you'd need to fake keys) and conflates two very different
  storage models. The `StorageManager` is also tightly coupled to Infinispan/H2MVStore
  integration patterns.

- **New module (chosen):** A clean `JournalStorage` SPI designed for append-only semantics.
  `drools-reliability` is unchanged and continues to serve users who prefer the DB-backed model.
  The two modules coexist; users pick one via their session configuration option.

**Choice:** New module. Clean separation of concerns; neither module is compromised.

---

### 9.3 Modify Capture Strategy

**Decision:** DRL `modify` blocks are rewritten at compile time (in durable mode) to emit a
`ModifyRecord` with a lambda class reference and parameter values, rather than a full object
snapshot.

**Options considered:**

- **a) Compiler-driven (chosen):** The DRL compiler detects `modify` blocks and generates an
  additional journal append call when `DurableSessionOption` is active. The lambda class name is
  deterministic from rule name + modify block index. Only applies to DRL `modify` — does not
  require changes to the Java API.

- **b) Runtime interception:** Bytecode/proxy wraps each setter call and captures them as
  journal records automatically. Rejected: the proxy overhead applies to every object whether
  journalling is active or not; setter interception is fragile (misses direct field access);
  very difficult to implement reliably in all JVMs.

- **c) Explicit API:** Users call `journal.modify(handle, obj -> obj.setAge(newAge))`. Rejected:
  requires a breaking API change for all DRL `modify` users; leaks journalling concerns into
  application code.

- **d) Hybrid:** Compiler handles DRL `modify`; plain `update()` falls back to full object
  snapshot. This is what was chosen — plain `update()` falls back to `InsertRecord` with full
  payload. The `ModifyRecord` optimisation applies only to DRL `modify` blocks.

**Choice:** (a) + (d). Compiler-driven for DRL `modify`, full-snapshot fallback for plain
`update()`. Maximum efficiency for the common DRL case; correctness guaranteed for all cases.

---

### 9.4 Page Boundary Strategy

**Decision:** Page boundaries are strategy-driven via a pluggable `PageRollStrategy` SPI.
Safepoints always force a page roll.

**Options considered:**

- **a) Entry count:** Roll every N records. Predictable page sizes but not aligned to consistent
  checkpoints.
- **b) Byte size:** Roll when page exceeds N bytes. Also not aligned to consistent checkpoints.
- **c) Time:** Roll every N seconds. Non-deterministic relative to session operations.
- **d) Explicit safepoint only:** Roll only on application-triggered safepoints. Simplest; page
  boundaries are always consistent checkpoints.
- **e) Hybrid (chosen):** Strategy-driven (pluggable), but safepoints always force a roll
  regardless. Users can combine `SafepointOnly`, `SizeThreshold`, `CountThreshold`, and
  `Composite` strategies. The invariant that every page boundary is a `SafepointRecord` is
  guaranteed — this simplifies rollback (always roll back to a page boundary).

**Choice:** Pluggable strategy with mandatory safepoint-forced rolls. Allows experimentation
while guaranteeing rollback semantics.

---

### 9.5 Object Storage Mode

**Decision:** Session-level default (embed or external reference) with a pluggable per-object
`ObjectStorageStrategy` override.

**Options considered:**

- **a) Session-level config only:** All objects embedded or all objects external. Simple but
  inflexible — a session may have both small POJOs (suited for embedding) and large entities
  (suited for DB reference).

- **b) Per-type annotation:** Objects annotate themselves as `@JournalEmbed` or
  `@JournalExternal`. Rejected: pollutes domain model with journal concerns.

- **c) Pluggable strategy (chosen as override):** A user-supplied `ObjectStorageStrategy`
  implementation decides per object. Mirrors the existing `JPAPlaceholderResolverStrategy`
  in `drools-reliability`.

- **d) Automatic size-based:** Objects below a threshold are embedded; larger ones are
  referenced. Rejected: size is not always the right criterion; some small objects may be
  sensitive, some large objects may change frequently and be better embedded to avoid DB lookups.

**Choice:** (a) + (c). Session-level default set via `DurableSessionOption`; per-object strategy
overrides the default. Maximum flexibility, minimum coupling.

---

### 9.6 Compaction Threading Model

**Decision:** Compaction runs in a separate thread or JVM and is fully non-blocking to the writer.

**Options considered:**

- **a) Background thread, session pauses for swap:** Compaction merges in the background but
  requires the writer to pause briefly for the atomic page chain swap. Rejected: introduces
  pause jitter in the writer; complicates the threading model.

- **b) Synchronous (explicit `compact()` call):** Compaction only runs when the application
  explicitly calls it. Rejected: requires the application to manage compaction scheduling; most
  users will not do this correctly.

- **c) Fully non-blocking, separate thread or JVM (chosen):** Compaction runs independently.
  The atomic compaction protocol (§7) ensures consistency without any coordination with the
  writer. The writer never pauses. The compactor can even run in a separate JVM (useful for
  operator-driven compaction or when the compaction process needs different resource limits).

**Choice:** (c). The four-step PREPARE/COMMIT protocol (§7) makes this safe without writer
coordination.

---

### 9.7 Page Index Persistence

**Decision:** The page index (which FactHandles and rule matches live in which pages) is not
separately persisted. It is rebuilt on restore by scanning pages sequentially.

**Options considered:**

- **a) Scan page headers on startup:** Each page has a small header summarising its contents.
  Faster than full page scan but adds write overhead (header must be updated on every roll).

- **b) Persistent index file:** The page index is durably written alongside the page chain.
  Fast restore but adds a write-path concern (index must be kept consistent with journal writes).

- **c) Derive lazily from full sequential scan (chosen):** Restore reads all pages sequentially
  anyway (replay is a bulk operation). The index is a derived view rebuilt during restore. No
  separate persistence needed; no write overhead; the restore path is simpler.

**Choice:** (c). Restore is an infrequent bulk operation. Optimising it with a separate index
adds ongoing write overhead that is not justified. The sequential scan is fast enough in practice
(Chronicle Queue replays 2M records in ~200ms).

---

### 9.8 TMS LogicalDependency Reconstruction

**Decision:** `InsertRecord` carries a `justifyingRuleMatchId` (a `long` surrogate key
referencing the `RuleMatchRecord` that caused the logical insert). On restore, the TMS chain
is reconstructed by looking up the activation from a `firedMatches` map built during the same
scan.

**Options considered:**

- **Option A (composite natural key):** `InsertRecord` carries `justifyingRuleName` +
  `justifyingFactHandleIds[]` as a composite key. Works but verbose — adds significant bytes
  to every logical `InsertRecord`.

- **Option B (re-fire justifying rules):** Rules that produced logical inserts are re-fired
  during restore so that `insertLogical()` runs naturally. Rejected: re-executing the RHS may
  have side effects beyond the logical insert; unreliable.

- **Option C (logical inserts as regular inserts, defer TMS):** Insert all facts normally and
  let re-firing rules recreate the TMS chain. Rejected: the "already fired" filter prevents
  re-firing, so TMS chains are never rebuilt.

- **Option D — surrogate ID on RuleMatchRecord (chosen):** `RuleMatchRecord` carries a
  session-scoped auto-incrementing `long` ID. Logical `InsertRecord`s carry this ID as
  `justifyingRuleMatchId`. On restore, a `firedMatches: Map<Long, Activation>` is built as
  records are scanned. After the full scan, TMS links are wired programmatically via
  `tms.restoreLogicalDependency(factHandle, activation)`. Since the journal is append-only and
  causal (a rule must fire before its logical inserts), the `RuleMatchRecord` always appears
  before the logical `InsertRecord`s it justifies. The ID is a single `long` — minimal overhead.

**Choice:** (D). Compact, self-describing, causally guaranteed. No side effects on restore.

---

### 9.9 Storage Library Selection

**Decision:** Chronicle Queue OSS as the default `JournalStorage` implementation; Aeron Archive
OSS as the distributed alternative. Both sit behind the `JournalStorage` SPI.

**Libraries evaluated:**

| Library                 | Verdict                        | Reason for rejection / notes                                 |
| ----------------------- | ------------------------------ | ------------------------------------------------------------ |
| **Chronicle Queue OSS** | **Default implementation**     | Sub-µs appends, multi-JVM on same host via mmap, atomic EOF markers, Apache 2.0 |
| **Aeron Archive OSS**   | **Distributed implementation** | Native UDP cross-machine, embeddable, Apache 2.0; slightly heavier API (SBE) |
| RocksDB                 | Rejected as default            | Single-writer only (no multi-JVM); LSM not optimised for append-only journal semantics; JNI native dependency |
| H2 MVStore              | Rejected                       | Already used in `drools-reliability`; single-writer; not optimised for sequential append; chunk-based not ideal for journal |
| LevelDB (Java)          | Rejected                       | Superseded by RocksDB; lower maintenance activity            |
| MapDB                   | Rejected                       | Not optimised for append-only; lower maintenance activity    |
| LMDB Java               | Rejected                       | Requires sorted keys (wrong model for sequential journal); LDAP licence compatibility concern |
| Kafka                   | Rejected                       | External server process required; too heavy for embedded use |
| Apache Pulsar           | Rejected                       | External server process required                             |
| Agrona                  | Not a storage library          | Used internally by Chronicle and Aeron; not a standalone persistence solution |

**Why Chronicle Queue over Aeron as default:**

- Chronicle Queue is purpose-built for embedded, single-host, ultra-low-latency journalling
- Simpler API (`BytesMarshallable` vs SBE XML schemas)
- Better optimised for sequential restore (ExcerptTailer look-ahead)
- The most common Drools deployment is single-host; cross-machine compaction is an advanced use case

**Why Aeron as distributed alternative rather than Chronicle Enterprise:**

- Chronicle Queue's cross-machine support is commercial (Enterprise edition), not Apache 2.0
- Aeron Archive supports cross-machine replication natively in the Apache 2.0 OSS version
- Both sit behind the same `JournalStorage` SPI — users switch implementations without
  changing application code

---

### 9.10 Compaction Atomicity Protocol

**Decision:** Four-step PREPARE/COMMIT protocol using journal appends as the commit mechanism.

**Options considered:**

- **Two-step (WRITE + COMMIT only):** Write merged page Pm, then append a single
  `CompactionCommitRecord`. Rejected: a restoring JVM that starts while Pm is being written
  (before the COMMIT) has no way to distinguish Pm from a regular page — it would read P1, P2,
  and Pm, duplicating facts.

- **OS-level atomic rename:** Write Pm, then atomically rename a `chain.meta` file. Rejected:
  rename atomicity is not reliable across all filesystems, particularly in multi-JVM scenarios;
  does not compose with Aeron Archive's non-filesystem model.

- **Four-step PREPARE/COMMIT (chosen):** Before writing Pm, append a `CompactionPrepareRecord`
  to the active journal. This single atomic append tells any concurrent reader: "Pm is pending,
  P1/P2 are still canonical." After Pm is fully written, append `CompactionCommitRecord` — this
  single atomic append makes Pm canonical. Both appends use the underlying journal's own
  crash-safe append guarantee (Chronicle EOF marker / Aeron append semantics). Deletion of P1/P2
  is lazy and does not affect correctness. See §7.3 for the full consistency table covering all
  crash scenarios.

**Choice:** Four-step PREPARE/COMMIT. The journal itself is the coordination medium — no
external lock files, no filesystem rename tricks. Works identically for both Chronicle Queue and
Aeron Archive implementations.

---

## 10. Out of Scope (v1)

- Schema evolution / migration tooling for `lambdaClassRef` changes
- Encryption of journal pages
- Distributed `drools-journal-aeron` implementation (documented as a future module; API is
  designed to accommodate it)
- Session replication / active-active clustering
- Streaming restore (restore while the session is live)
- Multi-entry-point journal coordination (each entry point has its own journal; cross-entry-point
  ordering is not guaranteed beyond what Drools already provides)
