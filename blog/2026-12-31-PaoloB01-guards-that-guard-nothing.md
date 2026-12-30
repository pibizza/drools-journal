---
layout: post
title: "Guards that guard nothing"
date: 2026-12-31
type: phase-update
entry_type: note
subtype: diary
projects: [drools-journal]
tags: [compaction, lifecycle, testing, journal-design]
---

The handover left me one concrete thing: a stashed red test for example E2, a retract
inside a compaction run of a fact born before it. I picked it up with Claude. Popped onto
the #84 branch, it failed exactly as it should:

    Expecting actual:
      {1L="retracted later", 2L="live"}
    to contain only following keys:
      [2L]

Fact 1 was back. The cause was three lines in `CompactionCoordinator.compact`: every
`RetractRecord` went into a global `retractedIds` set and never into the page buffer.
Reading the same loop, Claude noticed it had no branch for `UpdateRecord` at all.

## Red tests, and one that couldn't be red

Before writing E1, birth and death both inside the run, Claude said it would pass today,
and that this was fine. The old code never carried a retract, so "nothing of fact 1
survives" held for free. Its job was to be a guard for the rewrite. Once we started
carrying retracts for E2, the obvious way to get it wrong was to carry an orphan
`RETRACT 1` too.

E3, E4 and "compaction carries `UPDATE`" went red one at a time, each for the reason the
spec gives. E3 left a lone `RetractRecord[factHandleId=1]` after the merge: the insert was
dropped because of a retract that sat *after* the run. E4 left only `INSERT 1 (A:20)`,
the resurrection with the old value. The live-fact `UPDATE` test kept only `original`.

Four red, one green guard, all pointing at the same thing: facts were judged against the
whole journal, while the rule in §4 judges each fact only by its own records inside the
run.

## The rewrite was small

Claude sketched the change before touching code, and I agreed to one deliberate
asymmetry. Facts follow the lifecycle rule now; matches keep the old rule until #85,
including "a retract anywhere kills the match".

```java
final Set<Long> closedFactIds = new HashSet<>(bornInRun);
closedFactIds.retainAll(diedInRun);
// ...
if (record instanceof RetractRecord retract) {
    return closedFactIds.contains(retract.factHandleId());
}
```

Claude had promised to first find the existing tests that depended on early dropping,
then caught itself. That can't be known before the rule changes. The full build, run
with `-Dmaven.test.failure.ignore=true`, answered it: none. The handover expected to
update some for E3, but the behaviour had never been pinned by a test at all.

## Guards that guard nothing

For the review I asked Claude to check the new tests against the old ones too, not just
the production code. That is where the interesting finding was.

`compact_insertModifyRetractLifecycle_leavesNoRecordOfDeadFact` filtered on `INSERT` and
`MODIFY` only. It was written when compaction never carried a retract, so it never needed
to look for one. Now that retracts flow, it was blind to the exact risk the rewrite
introduced. `compact_phase2_mergedPage_containsOnlyLiveFacts` counted inserts only. And
Claude pointed out that E2, the test that started all this, checked the restore result
but not the structure, unlike E3 and E4, and never checked that fact 3 was dropped, as
the spec says.

We tightened all three onto one helper, `recordsOfFact`, which matches every record a
fact can have. Chronicle got `compaction_mergedPageCarriesRetractRecord`, because a
retract had never reached `writeMergedPage` before.

A green guard still proves nothing by itself, so Claude proposed a throwaway mutation:
make `isDead` keep every `RetractRecord`, and see what goes red. Exactly the four
expected tests did: E1, E2, and the two tightened ones. Then the line went back.

The lesson is now in the gotchas of `IDEAS.md`. When compaction starts carrying a record
type, every "nothing survives" assertion written before has to be checked against it.

Full build green, committed as `448f146` with `DESIGN.md` updated. Still open on #84:
fail-fast in `ScanCursor` for an `UPDATE` or `MODIFY` of a fact that isn't alive,
`UPDATE` in `scanLiveness`, the ADR, and the fact questions in §8 of the spec.
