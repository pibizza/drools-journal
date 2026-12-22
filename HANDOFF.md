# Session Handover — drools-journal

**Date:** 2026-12-22
**Branch:** `fix/65-tms-journal-consistency` — pushed; PR not opened yet (more #65 work to come).

---

## What Changed This Session

- **#65 re-scoped** (issue body rewritten): its premise is obsolete since #72; it now
  tracks four problems in how TMS activity reaches the journal.
- **(1) done — 691d88b:** a plain `insert()` from a consequence is no longer journaled
  as logical (decided from the handle's `JUSTIFIED` `EqualityKey`).
- **(2) done — 457b60d:** `RuleMatchRecord.justifiedFactHandleIds`, filled in
  `afterMatchFired` from the match's TMS logical dependencies; restore wires every
  justification and skips those whose match doesn't re-form (fixes the restore NPE).
  `drools-journal-core` now depends on `drools-tms`.
- **Rejected:** a global `KnowledgeHelperFactory` hook — use per-session events.

---

## Where to Start Next

#65 point 3, dead matches in compaction. Source: `RuleEventListener.onDeleteMatch`
(`kie-internal`): fires for fired matches, not for an explicit delete of a logical
fact. Ignore never-fired matches; a re-fired match has several journal ids for one
tuple. Needs a new journal fact "match M dead" → `CompactionCoordinator.isDead`.
Then point 4 (verify with a test), SNAPSHOT spec update (B.1/B.4/A.3), PR.

---

## Open Items

- Untracked spike files in `drools-journal-tests`: `SpikePerson`, `TmsJournalSpikeTest`,
  `TmsEventsSpikeTest` — experiment reference; delete before the PR.
- Optional cleanup: `InsertRecord.justifyingRuleMatchId` is now redundant.
- Everything else unchanged — `git show a49e2ec:HANDOFF.md`.

---

## References

| What | Path |
|------|------|
| #65 scope | `gh issue view 65` |
| Experiments and findings | `blog/2026-12-22-PaoloB01-justification-nobody-wrote.md` |
| Journal write side | `drools-journal-core/.../JournallingRuntimeEventListener.java` |
| Restore wiring | `JournalledRuntimeComponentFactory.wireTms` |
| Compaction liveness | `CompactionCoordinator.isDead` |
| SNAPSHOT spec | `specs/2026-10-05-snapshot-mode-design.md` |
