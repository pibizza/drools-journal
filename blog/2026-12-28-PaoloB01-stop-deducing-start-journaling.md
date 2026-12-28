---
layout: post
title: "Stop deducing, start journaling"
date: 2026-12-28
type: pivot
entry_type: note
subtype: diary
projects: [drools-journal]
tags: [compaction, tms, lifecycle, journal-design]
---

The #65 handover left one thing to rediscuss: the provisional rule for carrying a
`MATCH-DELETE` through compaction, and a suspicion that `RetractRecord`s had the
same problem. I asked Claude to check the suspicion first.

## A retract that vanishes

Compaction in JOURNAL mode merges contiguous runs of sparse pages, and a run can
start in the middle of the journal. Claude wrote the test in a few lines: fact 1
inserted in a dense page that stays, retracted in a page inside the run.

    p0  out   INSERT 1  INSERT 2
    p1  run   RETRACT 1
    p2  run   INSERT 3  RETRACT 3

After the merge, restore returned `{1L="retracted later", 2L="live"}`. The retract
was never carried into the merged page, so fact 1 came back from the dead. The bug
predates #65.

Claude's fix proposal was a rule for "killer" records: carry a retract or a delete
only if its target still has records in a page before the run. I couldn't follow it
in the chat, so I asked for a short markdown note with the examples and the code
locations. Reading it on my own was much faster than scrolling back.

## From "local" to "closed intervals"

My first reaction was simpler: a retract can be dropped only if its insert is in the
same run, otherwise carry it. Claude pointed out a gap. If the insert had already
been compacted away in an earlier merge, my rule would carry the orphan retract
forever.

That made me look again at why an insert could be "already compacted away". It's
because today's code collects retracted ids from the whole journal, pages after the
run included, and drops an insert whose retract comes later. I don't want that. I
want compaction to drop only closed intervals: insert…retract, both inside the run.
An insert alone stays, a retract alone stays. Then orphans can't exist.

The cost is that a dead fact can survive longer, and `scanLiveness` still counts it
as dead, so a page may get re-merged with the same content. That's wasted I/O, not
a correctness problem, and liveness deserves its own redesign anyway. I left it alone.

## The insert that isn't a birth

Claude went to write the tests and hit a snag: `session.update` is journaled as an
`InsertRecord` with the same id.

    INSERT  id=1  Person(A:20)
    ...
    INSERT  id=1  Person(A:15)      <- an update

So "insert seen in the run" doesn't mean "born in the run". An update and a retract
inside the run, with the real insert outside, would be dropped together, and the fact
would come back with its old value. Claude proposed fixing it by looking for the
fact's records before the run, which is the same look-behind as before, now needed for
correctness.

## Logical facts and a dangling pointer

Before going further I wanted the same clarity for logical inserts. My memory was
that logical facts get no retract. Claude checked with a golden test instead of
arguing, and I was wrong:

    RETRACT  id=1
    MATCH-DELETE  id=1
    RETRACT  id=2           <- withdrawn by the TMS
    RETRACT  id=3

So the lifecycle idea works for every id: a fact runs from `INSERT` to `RETRACT`, a
match from `MATCH` to `MATCH-DELETE`. One engine operation always lands in one page,
so a cascade is either fully inside a run or not at all. The real risk is cross
references. When a logical fact is deleted explicitly while its justifier stays
alive, the live match still says `justifies=[2]`. Drop fact 2 and restore ends up
calling `tms.insertPositive(null, …)`.

## The principle

Claude's fix was to make restore ignore links to facts it never saw. I suggested
something else: an explicit delete of a logical fact *is* an update of the match,
and should be journaled as one. Then I realised it's the same answer to the update
snag, and to the reason `MATCH-DELETE` exists at all. Keep the information explicit
in the journal instead of deducing it cleverly. The existing compaction code already
does enough strange things.

Claude's first sketch of the match change was `MATCH-DELETE` plus a fresh `MATCH`,
like a re-fire. I asked for a `MATCH-UPDATE` instead. The match keeps its id, and the
two lifecycles line up:

| Unit  | Birth    | State change            | Death          |
|-------|----------|-------------------------|----------------|
| fact  | `INSERT` | `UPDATE`, `MODIFY`      | `RETRACT`      |
| match | `MATCH`  | `MATCH-UPDATE`          | `MATCH-DELETE` |

With those records the compaction rule fits in one sentence: drop a unit if its birth
and its death are both inside the run, carry everything else as it is.

We wrote it down as a conceptual spec with eight worked examples
(`specs/2026-12-28-explicit-lifecycle-compaction-design.md`) and split the work: #84
for the new records, #85 for the compaction rule. #65 is merged. The red test for the
vanishing retract is waiting in a stash for #85.
