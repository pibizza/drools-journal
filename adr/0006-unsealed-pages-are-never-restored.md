# 0006 — Restore and unsealed pages

Date: 2026-12-15
Status: Accepted

## Context and Problem Statement

The original design spec says that "a rollback on restore discards all records
written after the most recent `SafepointRecord`" (§3.5, §8.2). The code drifted
from that. The restore-side discard was removed in 2026-08 on the assumption
that `scan()` only returns sealed pages. That holds for InMemory but not for
Chronicle, which lists its open page in the catalog and keeps appending to it
after a reopen. The rule has never been written down as an invariant that every
component must honour, so it got lost.

## Decision Drivers

* Crash consistency: a restored session must reflect a consistent checkpoint, never half a `fireAllRules()` cycle
* One rule for every backend, checked by a test that runs on all of them
* Builds on ADR-0005: one logical page = one physical page, closed only by a safepoint

## Considered Options

* **Option A** — The storage guarantees it: an unsealed page never appears in the index or in `scan()`
* **Option B** — The restore guarantees it: it discards every record after the last safepoint (original spec)
* **Option C** — Both: the storage guarantees it, and the restore checks it again

## Decision Outcome

**Invariant: an unsealed page is never restored.** It must hold always, on every
backend, whether the restart follows a crash or a clean shutdown.

Consequences that every component must respect:

1. A restored session reflects exactly the last safepoint plus committed merged
   pages. Nothing written after the last safepoint survives a restart.
2. On reopen, the writer always starts a new page. An unsealed page is never
   resumed, and a later safepoint can never seal it.
3. An unsealed page never appears in `IndexStatus.livePageIds()` or in `scan()`,
   and is never a compaction candidate.
4. An unsealed page may stay on disk as an orphan or be deleted; physical
   cleanup is not a correctness concern.
5. A contract test on every backend checks it: write records, restart without
   `fireAllRules()`, and assert that none of them are restored.
6. Every sealed page — session or merged — ends with a `SafepointRecord`;
   `compact()` already appends one to each merged page. The restore-side check
   relies on it.

Chosen option: **Option C**. The storage is the primary guarantee (ADR-0005,
rule 3: the catalog lists only sealed pages). `RestoreEngine` checks it again:
it applies records only up to the last `SafepointRecord` and discards the rest,
as the original spec required. The second check costs a few lines and protects
against a backend that gets the first one wrong (e.g. a future Aeron backend).

### Positive Consequences

* Crash consistency is a written rule, not an emergent property of one backend
* Matches the original spec's guarantee, with both mechanisms made explicit
* A faulty backend cannot leak unsealed records into a restored session

### Negative Consequences / Tradeoffs

* Chronicle must change: register pages only when sealed, and start a new page
  on reopen (#78)
* `RestoreEngine` buffers records until the next safepoint again, the buffer the
  2026-08 change removed
* Up to one `fireAllRules()` cycle of work is lost on crash, by design (as in
  the original spec)

## Pros and Cons of the Options

### Option A — Storage only

* ✅ Simplest readers; matches what InMemory already does
* ❌ A backend bug leaks unsealed records silently; only the contract test would catch it

### Option B — Restore only

* ✅ Exactly what the original spec describes
* ❌ Index and `scan()` would still expose unsealed pages, so compaction and any
  other reader would each need their own defence

### Option C — Both

* ✅ Primary guarantee in one place (storage), safety net in the one reader that matters most (restore)
* ❌ Some redundancy: two places to keep in line with the invariant

## Links

* [Original design spec](../specs/2026-04-09-original-design-spec.md) §3.5, §8.2 — rollback to safepoint
* [ADR-0005](0005-one-logical-page-equals-one-physical-page.md) — page model; rule 3 (catalog lists only sealed pages)
* [ADR-0003](0003-safepoint-sealing-protocol.md) — "records after the last safepoint are discarded on restore"
* Blog 2026-08-27 "The Buffer That Wasn't Needed" — where the restore-side discard was removed
* Issue [#78](https://github.com/pibizza/drools-journal/issues/78) — Chronicle implementation
