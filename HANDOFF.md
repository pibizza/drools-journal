# Session Handover — drools-journal

**Date:** 2026-12-30
**Branch:** `feat/84-explicit-lifecycle-records` (pushed, no PR yet) — #84 in progress.

---

## What Changed This Session

- **#84 / #85 re-cut by unit** (issues, epic #38 and spec §7 updated):
  #84 = fact lifecycle end to end; #85 = match lifecycle (`MATCH-UPDATE`, E7).
  Why: the old compaction silently drops `UPDATE` and leaves orphan state changes.
- `83e9821` — `UPDATE` record for `session.update` (listener, restore, Chronicle).
- `3a4f88e` — I3 was broken (a retract after a restart was journaled with a dead
  fact's id). Fixed: the journal owns fact ids; the listener translates Drools handle ids.
- New gotcha in `IDEAS.md`: event order when a consequence deletes its own fact.

---

## Where to Start Next

1. `git stash pop` on this branch → E2 red test
   `compact_retractInTheRunOfFactOutsideIt_factStaysRetracted`. Check it's red for the
   right reason.
2. Add red tests E1, E3, E4, plus "compaction carries `UPDATE`" (today it's dropped).
3. Rewrite `CompactionCoordinator.compact` with the per-unit rule for facts; matches
   unchanged until #85. Update the tests that encode early dropping (E3).
4. Then: fail-fast in `ScanCursor` on `UPDATE`/`MODIFY` of a fact that isn't alive;
   `scanLiveness` for `UPDATE`; ADR (include "handle id not journaled"); §8 fact questions.

---

## Open Items

- Remaining #84 checklist: see the issue (4/11 done).
- Still open in `IDEAS.md`: unjournaled fires during restore regeneration.
- `drools.update(FactHandle, Object)` didn't propagate in a spike — cause unknown.

---

## References

| What | Path |
|------|------|
| Design (§4 examples E1–E8, §7 split) | `specs/2026-12-28-explicit-lifecycle-compaction-design.md` |
| Session narrative | `blog/2026-12-30-PaoloB01-ids-belong-to-journal.md` |
| Compaction | `CompactionCoordinator.compact` / `isDead` / `flushPageLiveness` |
| Fact ids | `JournallingRuntimeEventListener.journalFactIds` |
