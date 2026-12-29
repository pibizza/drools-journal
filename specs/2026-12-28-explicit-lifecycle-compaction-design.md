# Explicit lifecycle records and lifecycle-based compaction

**Date:** 2026-12-28
**Status:** agreed in discussion, not implemented
**Origin:** #65 follow-ups (`IDEAS.md`, 2026-12-23 compaction entry). Replaces the
provisional "carry a `MATCH-DELETE` unless its match is in the run" rule from #65.

This document is conceptual. It says *what* the journal must say and *what* compaction
may drop, with examples. Code details are left to the implementation.

---

## 1. Principle: explicit journal, no clever inference

The journal records every engine state change that matters as an explicit record.
Compaction and restore read those records; they never reconstruct engine behaviour from
indirect evidence.

Inferences that broke, and why the principle exists:

| Inference | Why it fails |
|---|---|
| "a fact retracted ⇒ its matches are dead" | a match also dies on a modify, or when a negated fact arrives (fixed in #65: `MATCH-DELETE`) |
| "the first `INSERT` of an id seen in the run is the fact's birth" | `session.update` is journaled as an `INSERT` with the same id, so it may be an update of a fact born earlier |
| "a live match's `justifies` names live facts" | an explicit `delete` of a logical fact leaves its justifier alive, still naming the deleted fact |

Rule of thumb: when choosing between "add or extend a record" and "derive it from
existing records", add the record.

---

## 2. Units and lifecycles

Every journal record except `SAFEPOINT` belongs to exactly one **unit**, identified by an
id. A unit has an explicit birth, optional state changes, and an explicit death:

| Unit | Birth | State change | Death |
|---|---|---|---|
| fact (stated or logical) | `INSERT` | `UPDATE` *(new)*, `MODIFY` | `RETRACT` |
| match | `MATCH` | `MATCH-UPDATE` *(new)* | `MATCH-DELETE` |

A unit's **lifecycle** is its birth record, its state changes and its death record. A
unit with no death record is alive.

---

## 3. New records

### 3.1 `UPDATE` (fact)

Written for `session.update(handle, object)`: the full new state of an existing fact.
Today this is an `INSERT` with the same id; from now on `INSERT` means birth only.

```
before                          after
INSERT  id=1  Person(A:20)      INSERT  id=1  Person(A:20)
MATCH   id=1  rule=Adult        MATCH   id=1  rule=Adult
SAFEPOINT                       SAFEPOINT
INSERT  id=1  Person(A:15)      UPDATE  id=1  Person(A:15)
MATCH-DELETE  id=1              MATCH-DELETE  id=1
SAFEPOINT                       SAFEPOINT
```

`MODIFY` (precompiled lambda delta) is unchanged; it is also a state change.

### 3.2 `MATCH-UPDATE` (match)

Written when a live match's state changes without the match dying. It carries the
match's **full new `justifies` list**: the new state, not a delta.

First case: an explicit `delete` of a logical fact whose justifier stays alive.

```
INSERT  id=1  Person(A:20)
INSERT  id=2  logical  String(adult)
MATCH   id=1  rule=Adult  facts=[1]  justifies=[2]
SAFEPOINT
RETRACT       id=2                       <- explicit session.delete of the logical fact
MATCH-UPDATE  id=1  justifies=[]         <- new: the match lives on, justifying nothing
SAFEPOINT
```

Open question: should a re-fire also become a `MATCH-UPDATE` (same Drools `Match`
object, same id) instead of today's `MATCH-DELETE old` + `MATCH new`? See §8.

### 3.3 Invariants the journal then guarantees

- **I1 — one operation, one page.** A safepoint follows a complete `fireAllRules`, so all
  records of one engine operation (a retract and its whole cascade) are in the same page.
- **I2 — every death is journaled.** Fact death, explicit or by the TMS: `RETRACT`.
  Match death (retract, modify, negation): `MATCH-DELETE`. Verified by golden tests
  `retractAndFire_factOfFiredMatch_journalsMatchDelete` and
  `retractAndFire_justifierOfTwoLogicalFacts_journalsRetractOfEach`.
- **I3 — ids are unique in the journal.** One id, one unit. *Not yet guaranteed for facts
  after a restore* (see `IDEAS.md`, "Fact handle ids after a restore"). It is a
  prerequisite of §4 and must be verified first.
- **I4 — a live match names only live facts.** Its `facts` die only with it (I2). Its
  `justifies` is kept current by `MATCH-UPDATE`.

---

## 4. Compaction rule

> Compaction drops a unit **if and only if its birth record and its death record are
> both inside the run**. Every other record in the run is carried to the merged page
> unchanged and in order. Nothing outside the run is consulted.

There is no global "retracted ids" or "deleted match ids" set, no look-behind, and no
look-ahead. Each unit is judged only by its own records inside the run.

### Examples

In the examples, pages marked `run` are being merged and `out` pages stay.

**E1 — whole life inside the run: dropped.**
```
p0 run   INSERT 1        |
p1 run   RETRACT 1       |     → nothing of fact 1 survives
```

**E2 — born before the run, dies inside it: carried.** (Today's bug: the retract is
lost and fact 1 comes back on restore.)
```
p0 out   INSERT 1  INSERT 2
p1 run   RETRACT 1       → merged page keeps RETRACT 1
p2 run   INSERT 3  RETRACT 3   → fact 3 dropped
```

**E3 — born in the run, dies after it: carried.** (Behaviour change: today the insert is
dropped early because the retract exists later.)
```
p0 run   INSERT 1        → merged page keeps INSERT 1
p1 run   ...
p2 out   RETRACT 1
```

**E4 — update inside the run, birth outside.** Only correct because `UPDATE` ≠ `INSERT`.
```
p0 out   INSERT 1 (A:20)
p1 run   UPDATE 1 (A:15)  → no birth in the run: carry UPDATE 1 and RETRACT 1
p2 run   RETRACT 1
```
With today's `INSERT` for updates, "birth and death in the run" would wrongly drop both,
and `INSERT 1 (A:20)` in p0 would resurrect the fact with its old value.

**E5 — match born outside, dies inside: carried.**
```
p0 out   INSERT 1  MATCH 7 facts=[1]
p1 run   MATCH-DELETE 7   → carried
```

**E6 — logical cascade.** A rule inserts two logical facts; the stated fact is later
retracted.
```
p0   INSERT 1 | INSERT 2 logical | INSERT 3 logical | MATCH 1 facts=[1] justifies=[2,3]
p1   RETRACT 1 | MATCH-DELETE 1 | RETRACT 2 | RETRACT 3
```
Four units: fact 1, match 1, facts 2 and 3. By I1 each line is a whole page.
- run = {p0, p1}: all four lifecycles closed, everything dropped;
- run = {p1} only: no birth in the run, everything carried;
- run = {p0} only: no death in the run, everything carried.

The cascade is never half-compacted.

**E7 — explicit delete of a logical fact.**
```
p0 run   INSERT 1 | INSERT 2 logical | MATCH 1 facts=[1] justifies=[2]
p1 run   RETRACT 2 | MATCH-UPDATE 1 justifies=[]
```
- fact 2: closed, so dropped;
- match 1: alive, so `MATCH 1` and `MATCH-UPDATE 1` are carried;
- fact 1: alive, so carried.

On restore match 1 ends with `justifies=[]`: nothing points to the dropped fact 2. Without
`MATCH-UPDATE`, `MATCH 1 justifies=[2]` would be carried alone and restore would try to
wire a non-existent fact (today: `tms.insertPositive(null, …)`).

**E8 — no orphans.** A death record is dropped only together with its birth, and a
birth only together with its death. A death record whose target was "already compacted
away" cannot exist.

### Why references stay sound

Records name other units: `MATCH.facts`, `MATCH.justifies`, and the logical
`INSERT.justifiedBy`. A carried record can name a dropped unit only if that unit died
inside the run. By I4 a live match names no dead fact, and a dead match's own
`MATCH-DELETE` is carried with it, so restore never sees a live reference to a dropped
unit. As defence in depth, restore keeps treating an id it never saw as dead.

---

## 5. What is deliberately unchanged

- **`scanLiveness` stays as is.** It only selects *which* contiguous runs to merge, and any
  contiguous run merges correctly under §4. With E3 a page can look sparse while compaction
  cannot shrink it, so it gets re-merged with the same content. That is wasted I/O, not a
  correctness problem. A better liveness ("what would merging these pages drop?") is a
  separate concern.
- **Contiguous runs only.** The merged page takes the run's slot (unchanged from #66).
- **SNAPSHOT mode.** The run is the sealed prefix and the same rule applies.

---

## 6. Restore, conceptually

- `INSERT` creates a fact, `UPDATE` replaces its state, `MODIFY` applies a delta,
  `RETRACT` removes it.
- `MATCH` records a fired match and its justifications, `MATCH-UPDATE` replaces them, and
  `MATCH-DELETE` removes the match and its justifications.
- An id never seen is dead.

---

## 7. Work split

Split by unit, not by layer (re-cut 2026-12-29). The old compaction silently drops
`UPDATE` and leaves orphan state changes behind (E3), so shipping the records without
the compaction would need throwaway transitional code. Each issue closes one unit across
journal, restore and compaction.

1. **Fact lifecycle — #84** (first).
   - `UPDATE` for `session.update`: listener, restore, Chronicle serialization.
   - Verify I3 first; if fact ids can collide after a restore, fix it here.
   - Rewrite `compact` to the §4 rule for facts; matches keep today's handling.
   - Tests E1–E6 and E8 for facts, starting from E2, which is red today:
     `compact_retractInTheRunOfFactOutsideIt_factStaysRetracted`.
   - Update the existing tests that encode early dropping (E3).
   - Restore fails fast on an `UPDATE` / `MODIFY` of a fact that is not alive (E8 makes
     orphans impossible).
   - ADR for the principle in §1.
   - Settle the open questions in §8 that touch facts.
2. **Match lifecycle — #85** (after 1).
   - `MATCH-UPDATE` for an explicit delete of a logical fact: listener, restore,
     Chronicle serialization.
   - Extend the §4 rule to matches; tests E5, E6 (match side), E7.
   - Settle the re-fire question in §8.

---

## 8. Open questions

- **Re-fire as `MATCH-UPDATE`?** One id per Drools `Match` would be more uniform. Check
  first that restore and `ReplayFilter` do not rely on the re-fire getting a new id.
- **Stated insert of an object equal to a logical fact.** The TMS may turn the fact
  stated and drop its justifications. Is this a real case for us, and what must be
  journaled (an `UPDATE`? a `MATCH-UPDATE` per justifier)?
- **`INSERT.justifiedBy`.** It is redundant once `MATCH.justifies` and `MATCH-UPDATE` carry
  every justification. Remove it (existing optional cleanup)?
- **Existing journals.** Journals written before `UPDATE`/`MATCH-UPDATE` exist would be
  misread. We assume no compatibility is needed yet; confirm.
