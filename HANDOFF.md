# Session Handover — drools-journal

**Date:** 2026-12-31
**Branch:** `feat/84-explicit-lifecycle-records` (pushed, no PR yet) — #84 in progress.

---

## What Changed This Session

- `448f146` — compaction follows the **fact lifecycle rule** (spec §4): a fact's records
  are dropped iff its `INSERT` and `RETRACT` are both in the run; everything else
  (`INSERT`/`UPDATE`/`MODIFY`/`RETRACT`) is carried. Matches unchanged until #85.
- Tests E1–E4 + "carries `UPDATE`" in `CompactionCorrectnessTest`; Chronicle
  `compaction_mergedPageCarriesRetractRecord`. No existing test pinned early dropping.
- Review: absence assertions tightened onto `recordsOfFact`; guards proven by mutation.
  Gotcha logged in `IDEAS.md`. `DESIGN.md` compaction section updated.
- #84 checklist: 6/11 done.

---

## Where to Start Next

1. **Fail-fast in `ScanCursor.move`**: `UPDATE`/`MODIFY` of a fact not alive →
   `IllegalStateException`. Fix the stale comment at `ScanCursor.java:55-57` and the
   matching "tolerated until #84" in `DESIGN.md` (restore phase 1 row).
2. `scanLiveness` / `flushPageLiveness`: count `UPDATE` as a live-fact state change.
3. ADR "explicit journal, no clever inference" (include "handle id not journaled").
4. Spec §8 fact questions; then PR for #84.

Optional (review): E6 run={p0} restore test as a guard for the fact/match asymmetry
until #85; E4 variant with `MODIFY`.

---

## Open Items

*Unchanged — `git show HEAD~1:HANDOFF.md`*

---

## References

| What | Path |
|------|------|
| Design (§4 E1–E8, §8) | `specs/2026-12-28-explicit-lifecycle-compaction-design.md` |
| Session narrative | `blog/2026-12-31-PaoloB01-guards-that-guard-nothing.md` |
| Compaction | `CompactionCoordinator.compact` / `isDead` / `flushPageLiveness` |
| Restore cursor | `ScanCursor.move` |
