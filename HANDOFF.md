# Session Handover — drools-journal

**Date:** 2026-12-08
**Branch:** `main` (epic work merged via #80). `epic-snapshot-mode` is frozen.

---

## What Changed This Session

- **#75 done.** InMemory `buildIndex()` now splices over the whole live list,
  like Chronicle's `CatalogIndex`. Two-cycle SNAPSHOT tests on InMemory and a
  Chronicle IT (reopen + restore). PR #79 merged; #75 closed by hand and ticked
  in #38. Full build: 182 tests green.
- **ADR-0005 accepted:** one logical page = one physical page. The catalog and
  `livePageIds()` hold sealed pages only; only `safepointOnly()` is supported.
  ADR-0001 status points to it, IDEAS 2026-05-27 is parked, DESIGN.md is aligned.
- **#78 opened** (in the #38 checklist): Chronicle `roll()` writes `pageCreated`
  when it opens a page, so the open page shows up in `livePageIds()`. Until it's
  fixed, the Chronicle IT checks only `m-` pages.
- **#58 was already fixed** (PR #60, 2026-10-02); the previous handover's note
  was stale.

---

## Where to Start Next

**Workflow changed:** no epic branches. One branch per issue from `main`, PR
into `main`; handover and docs travel on the issue branch (CLAUDE.md Rules).
#38 is a tracking issue; `design/JOURNAL.md` is historical, no longer updated.

Next: **#78** on `fix/78-…` from `main` (small, well scoped), then
#65 → #62 → #63. #74 and #76 need discussion before code.

---

## Open Items / Notes

- DESIGN.md Chronicle section still says "One Chronicle Queue instance per
  session directory" (stale since ADR-0002).
- ADR-0003 is *Proposed* in the file but *Accepted* in INDEX.md; its
  commit-sealing mechanism was superseded by #56.
- #55 (catalogWriter concurrency): unchanged.
- Branches `feat/64-…` and `fix/75-…` are kept locally and on origin.

---

## References (locate on demand)

| What | Path |
|------|------|
| Page model ADR | `adr/0005-one-logical-page-equals-one-physical-page.md` |
| Chronicle catalog writes | `drools-journal-chronicle/.../ChronicleJournalStorage.java` → `roll()`, `reopenExisting()` |
| SNAPSHOT spec | `specs/2026-10-05-snapshot-mode-design.md` (Part B.2) |
| Epic journal | `design/JOURNAL.md` |
| Latest blog | `blog/2026-12-08-PaoloB01-settling-what-page-is.md` |
