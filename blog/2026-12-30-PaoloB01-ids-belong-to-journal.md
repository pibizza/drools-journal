---
layout: post
title: "The ids belong to the journal"
date: 2026-12-30
type: phase-update
entry_type: note
subtype: diary
projects: [drools-journal]
tags: [update-record, fact-ids, restore, compaction, journal-design]
---

I picked up #84 from the handover with Claude: journal `session.update` as its own
record instead of an `INSERT` with the same id. Claude proposed starting from the golden
tests, and I stopped it before the first edit with a question: why a new `UPDATE` at
all, when we already have `MODIFY`?

## Not a new name, a missing fact

Claude started from the shapes. A `MODIFY` is a delta, a precompiled lambda plus its
parameters, while `session.update(handle, obj)` only gives us the whole new object. Then
it got to the real point with example E4 of the spec:

    p0  out   INSERT 1 (A:20)
    p1  run   INSERT 1 (A:15)    <- really an update
    p2  run   RETRACT 1

Compaction sees a birth and a death inside the run and drops both. Restore finds the old
`INSERT` in p0, and the fact comes back aged 20.

I rephrased it for myself: an `UPDATE` says "this fact already exists". It records the
presence of an earlier `INSERT`, so nobody has to go looking for it. That fits the
principle from the last session: the journal records the event, and rebuilding needs as
little intelligence as possible. We replace an `INSERT` with an `UPDATE`; `MODIFY` stays.

The red step was four existing goldens in `JournalledKieSessionTest`, each with one line
flipped from `INSERT id=1 …` to `UPDATE id=1 …`. Going green brought `UpdateRecord`,
`JournalStorage.update`, the printer and the listener. The full build then showed what
else depended on update-as-insert: two restore goldens, a Chronicle IT hitting the stub,
and one real failure. `ScanCursor` ignored the new record, so after a restart a person
came back aged 20 instead of 10 and kept justifying a logical fact that should have gone.

## "Why do we ignore it?"

Claude made the restore skip an `UPDATE` of a fact that isn't alive. I asked why. Claude
gave two reasons, that `ModifyRecord` already does it and that the spec says an id never
seen is dead, and then admitted neither held up. The spec rule is defence in depth for
references, not for state changes. An orphan `UPDATE` means a broken journal, and failing
fast would show it.

The reason it couldn't fail fast yet was in `CompactionCoordinator.compact`, and Claude
went to read it. The loop that fills the merged page only collects inserts, modifies and
match records, so on this branch every `UPDATE` vanished in compaction, and no test had
noticed. Worse, the global retracted-id set drops an insert whenever a retract exists
anywhere later. Any update or modify of that fact in a page that stays becomes an orphan.
That is probably why `MODIFY` tolerates missing facts in the first place.

## Cutting by unit instead of by layer

So #84 (records) and #85 (compaction) didn't separate cleanly. Shipping the record alone
meant teaching the old compaction about `UPDATE`, code that #85 would throw away. I wanted
to fix the whole thing in this item rather than defer again.

Claude proposed re-cutting by unit, and I took it. #84 is now the fact lifecycle end to
end: record, restore, Chronicle, lifecycle compaction for facts, the fail-fast. #85
becomes the match lifecycle, with `MATCH-UPDATE` and example E7. The dangling `justifies`
that #85 fixes already exists with the old compaction, so nothing regresses in between.

Chronicle serialization followed, with two storage tests: a direct write, and an
`UpdateRecord` inside `writeMergedPage`, the path the new compaction will need. First
commit on the branch.

## One id, two facts

The spec makes invariant I3, one id for one fact, a prerequisite of the compaction rule.
Nobody had checked it. The test was short: insert A and B, delete A, restart, delete B,
restart again.

    INSERT  id=1  Person(A:10)
    INSERT  id=2  Person(B:10)
    RETRACT  id=1
    SAFEPOINT  seq=0
    RETRACT  id=1        <- B, deleted in the second session
    SAFEPOINT  seq=1

The restore re-inserts B with `session.insert`, Drools hands it handle 1, and the
listener journals handle ids. B's death is written with A's id, and on the third start B
is back. Had the reused id belonged to a live fact, the wrong fact would have died.

I wanted it stated plainly before going on: the delete names the new id, the insert the
old one, and nothing in the journal links them. Drools could perhaps reassign the original
ids, but only through internal APIs, and the TMS creates its own handles. I doubted it.
What we need are permanent ids, separate from the handle id.

Claude's one correction was that the map needn't be persistent. The ids already live in
the journal records. The handle-to-journal-id map lasts one session and each restore
rebuilds it from `oldToNew`. New facts take ids after the highest one the scan saw, the
same pattern #65 used for match ids.

I also raised whether the record should keep the handle id next to the journal id. Claude
argued against: it means nothing outside the session, restore doesn't need it, and a field
that looks like an identity invites someone to use it as one. That goes in the ADR.

## A fact deleted under its own match

Before the listener change Claude flagged a case: a consequence that deletes the fact its
own match stands on. `afterMatchFired` runs after the consequence and still lists the
deleted handle, so dropping the mapping in `objectDeleted` would make the translation
throw. While a rule fires, the removal waits for the end of `afterMatchFired`.

Claude wrote that golden with its expected output and got it wrong in a good way. Drools
reports the match's deletion after `afterMatchFired`, so the journal also gets the
`MATCH-DELETE`:

    INSERT  id=1  Person(A:20)
    RETRACT  id=1
    MATCH  id=1  pkg=org.drools.journal.test  rule=Adult  facts=[1]
    MATCH-DELETE  id=1

Every death is on record, as I2 wants. The existing goldens stayed unchanged, since in a
fresh session journal ids and handle ids coincide, and the full build is green. Second
commit on the branch. What's left of #84 is the compaction itself, starting from the
vanishing-retract test that has been sitting in a stash since the last session.
