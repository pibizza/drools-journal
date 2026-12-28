# Session Handover — drools-journal

**Date:** 2026-12-28
**Branch:** `main` is current — #65 merged (PR #86). Next work: a new branch for #84.

---

## What Changed This Session

- **#65 closed and merged.** Two golden tests pin the retraction cascade shape
  (`MATCH-DELETE` on retract; a `RETRACT` per TMS-withdrawn logical fact).
- **Compaction bug verified (pre-existing):** a `RETRACT` in a run whose `INSERT` sits in
  an earlier page that stays is never carried, so the fact resurrects on restore.
- **Design agreed, written as a conceptual spec:**
  `specs/2026-12-28-explicit-lifecycle-compaction-design.md`.
  - Principle: explicit journal, no clever inference.
  - New `UPDATE` (fact) and `MATCH-UPDATE` (match, full `justifies` list) records.
  - Compaction drops a unit only if its birth and death are both in the run.
- **Issues created** in epic #38 after #65:
  - #84 — explicit lifecycle records (first);
  - #85 — lifecycle-based compaction (after #84).

---

## Where to Start Next

1. Branch from `main` for #84. Read the spec §1–§3, §6–§8 first.
2. Start with the golden tests for the two new journal shapes (spec §3.1, §3.2), then
   the listener, restore and Chronicle serialization. Write the ADR for the principle.
3. Decide the open questions in spec §8 as they come up (re-fire as `MATCH-UPDATE`?).

---

## Open Items

- **#85 red test E2** is in a local `git stash` ("#85 E2 red test…"). Pop it on the #85
  branch.
- **Invariant I3** (fact ids unique after a restore) is unverified and is a prerequisite
  of #85 (`IDEAS.md`).
- **Still open in `IDEAS.md`:** unjournaled fires during restore regeneration.
- `drools.update(FactHandle, Object)` didn't propagate in a spike — cause unknown.

---

## References

| What | Path |
|------|------|
| Design for #84 / #85 | `specs/2026-12-28-explicit-lifecycle-compaction-design.md` |
| Session narrative | `blog/2026-12-28-PaoloB01-stop-deducing-start-journaling.md` |
| TMS event order gotcha | `IDEAS.md` § Gotchas, 2026-12-28 |
| Compaction | `CompactionCoordinator.compact` |
| Journalling listener | `JournallingRuntimeEventListener` |
