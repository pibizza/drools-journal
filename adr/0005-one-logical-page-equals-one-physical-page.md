# 0005 — Page model: logical and physical pages

Date: 2026-12-02
Status: Accepted

## Context and Problem Statement

What counts as a "page" has been reopened several times without a decision that
stuck. ADR-0001 kept size-based rolling and made the physical page the
compaction unit. ADR-0003 described three levels of page (logical, physical,
segment). Blog 2026-09-04 and #56 then dropped size-based rolling and defined
"in the catalog = sealed", but only InMemory followed that. Chronicle still
writes `pageCreated` when it opens a page, so its open append page shows up in
`indexStatus().livePageIds()`. InMemory registers a page only at the safepoint.
The gap came out in #75. Multi-page support (several physical pages under one
logical page) exists only in fragments and has never been designed.

## Decision Drivers

* One meaning of "live page" across all backends, written down once
* No backend or test uses size- or count-based rolling today; `safepointOnly()`
  is the default everywhere
* Compaction, restore and retirement are easier to reason about when page,
  safepoint interval and compaction unit are the same thing
* Keep the door open for multi-page support later without designing it now

## Considered Options

* **Option A** — One logical page = one physical page; only a safepoint closes a page
* **Option B** — Physical pages are the catalog unit; size-based rolling is supported (ADR-0001 direction)
* **Option C** — Two-level model now: logical pages in the catalog, physical sub-pages hidden inside the backend

## Decision Outcome

Chosen option: **Option A**, until multi-page support is designed in its own ADR.

The rules:

1. **A page is one safepoint interval.** A session page opens right after a
   safepoint and is closed only by the next safepoint. No other event closes it.
2. **A page is sealed when it is closed:** a session page by its
   `SafepointRecord`, a merged page by its `compactionCommit`.
3. **The catalog lists only sealed pages.** `IndexStatus.livePageIds()` holds
   sealed, non-retired pages in journal order. The open append page never
   appears in it.
4. **`scan()` returns only records from live pages.** Records in the open page
   are invisible to restore and compaction. This matches the rule that records
   after the last safepoint are incomplete.
5. **Only `PageRollStrategies.safepointOnly()` is supported.** Size and count
   thresholds stay in the API but are unsupported until the multi-page ADR.
6. **The page is the compaction unit.** ADR-0003's logical and physical levels
   are the same thing; the Chronicle segment (`.cq4`) level is unchanged.

### Positive Consequences

* `livePageIds()` means the same in every backend; the "catalog-visible =
  sealed" invariant relied on by #56 actually holds
* A page never contains half of a safepoint interval, so compaction can never
  merge records that restore would discard
* Ends a discussion that has been reopened several times

### Negative Consequences / Tradeoffs

* A Chronicle page grows without bound between two `fireAllRules()` calls
* Chronicle must change: register pages when sealed, and find the active page
  and the page counter on reopen without relying on the catalog
* Multi-page support needs a new ADR that will supersede or amend this one

## Pros and Cons of the Options

### Option A — One logical page = one physical page

* ✅ Matches the code that runs today (`safepointOnly()` default, no callers of size rolling)
* ✅ A single, simple definition of page, sealed and live
* ❌ No bound on page size between safepoints

### Option B — Physical pages as catalog unit, size-based rolling

* ✅ Bounded file size
* ❌ A page closed by size, before its safepoint, has no clear sealed state
* ❌ Compaction could merge records from an interval that restore would discard
* ❌ Never designed end to end; only partly implemented

### Option C — Two-level model now

* ✅ Likely the right long-term shape
* ❌ Requires designing multi-page support now, which is out of scope
* ❌ Adds a level of indirection nobody needs yet

## Links

* [ADR-0001](0001-decouple-storage-pages-from-safepoints.md) — size-based rolling deferred by this ADR; page IDs at creation still stand
* [ADR-0003](0003-safepoint-sealing-protocol.md) — "three levels of page" collapses to page + segment
* Blog 2026-09-04 "The Scan That Saw Too Much" — first "safepoints are the only page boundary" decision
* Issue [#56](https://github.com/pibizza/drools-journal/issues/56) — "catalog-visible = sealed" invariant
* Issue [#18](https://github.com/pibizza/drools-journal/issues/18) — original storage-page vs compaction-page question
* Issue [#75](https://github.com/pibizza/drools-journal/issues/75) — where the Chronicle divergence was found
* IDEAS.md 2026-05-27 — "Storage pages vs compaction pages", parked by this ADR
