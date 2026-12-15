# Session Handover — drools-journal

**Date:** 2026-12-15
**Branch:** `fix/78-chronicle-sealed-pages-only` — #78 code, ADR-0006 and this
handover; PR into `main` opened and merged at session end.

---

## What Changed This Session

- **Workflow:** epic branches dropped (#80, #81, #82). One branch per issue from
  `main`; handover and docs travel on the issue branch; `main` is protected
  (PRs only). #38 is a tracking checklist; `design/JOURNAL.md` is historical.
  20 merged branches deleted.
- **#78 done.** ADR-0006: an unsealed page is never restored (storage guarantees
  it, restore checks again). Chronicle writes `pageSealed` only at the safepoint;
  `atPath()` starts at `highestPageCounter() + 1` and deletes later page dirs;
  size/count rolls throw. `JournalStorage.discardUnsealed()` runs at session
  start. `RestoreEngine` discards records after the last safepoint. Every sealed
  page ends with a `SafepointRecord`. 191 tests green.
- **Original spec** copied verbatim to `specs/2026-04-09-original-design-spec.md`,
  linked from CLAUDE.md and DESIGN.md.

---

## Where to Start Next

**#65** (SNAPSHOT restore: surviving logical facts as plain facts) on
`feat/65-…` from `main`, then #62 → #63. #74 and #76 need discussion before code.

---

## Open Items / Notes

- 7 branches to check: `refactor/object-storage-strategy-payload` (2 unmerged
  commits), `refactor/remove-journalled-entry-point` (1), `refactor/test-naming`
  (1), each with a worktree in `.worktrees/`; local-only
  `chore/gitignore-local-settings`, `feat/35-external-ref-load`,
  `feat/37-journal-benchmarks`, `refactor/semantic-write-api`.
- DESIGN.md: Restore Phase 0 still describes scanning compaction records
  (superseded by the catalog, #56); the Chronicle section still says "One
  Chronicle Queue instance per session directory" (stale since ADR-0002).
- ADR-0003 is *Proposed* in the file but *Accepted* in INDEX.md.
- Chronicle `atPath()` assumes one writer per journal (it deletes unsealed page
  dirs on open).
- #55 (catalogWriter concurrency): unchanged.

---

## References (locate on demand)

| What | Path |
|------|------|
| Original design spec | `specs/2026-04-09-original-design-spec.md` |
| Unsealed-page invariant | `adr/0006-unsealed-pages-are-never-restored.md` |
| Page model | `adr/0005-one-logical-page-equals-one-physical-page.md` |
| Chronicle storage | `drools-journal-chronicle/.../ChronicleJournalStorage.java` |
| Latest blog | `blog/2026-12-15-PaoloB01-unsealed-page-never-restored.md` |
