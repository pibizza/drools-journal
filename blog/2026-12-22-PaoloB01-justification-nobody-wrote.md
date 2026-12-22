---
layout: post
title: "The justification nobody wrote down"
date: 2026-12-22
type: phase-update
entry_type: note
subtype: diary
projects: [drools-journal]
tags: [tms, restore, journal, drools-events, testing]
---

#65 was next on the list: in SNAPSHOT mode, restore surviving logical facts as
plain facts, because the merged page drops the `RuleMatchRecord` that justifies
them. Before any code I asked Claude to read the issue against the code.

It came back with: the premise is gone. Since #72 (12 November) compaction
carries every live `RuleMatchRecord` into the merged page. The justifier of a
live logical fact survives a merge, SNAPSHOT included. The issue was written in
October, before that fix.

## Understanding the problem before touching it

I didn't want to close it on that alone. I walked through the model with Claude
one step at a time: fact A activates rule R, R logically inserts L, and L lives as
long as the match holds. Then the two ways the match dies: A is retracted, or A
is modified so R stops matching.

Claude's first pass at "what could still go wrong" used an example I didn't
accept: two adults, each firing `insertLogical(new Alert(...))`. I said those
are two separate facts, two `new`s. Claude checked `drools-tms` instead of
arguing, and we were both partly right. The TMS looks objects up by equality:

    // TruthMaintenanceSystemImpl.insert()
    EqualityKey key = get(object);          // equals/hashCode, not identity
    ...
    fh = key.getLogicalFactHandle();        // reuse the existing handle

Without `equals`, two facts. With `equals` (or a record, or a String), one fact
with two justifications. And `SimpleBeliefSystem` only propagates the insert
when the belief set was empty, and only deletes when it becomes empty again.
So `objectInserted` fires for the first justification, `objectDeleted` for the
last, and nothing in between.

## Six experiments, three bugs

We wrote a spike test that prints the journal and the events instead of
asserting anything. Three rules: a logical inserter on `Integer`, a rule doing a
plain `insert("plain")`, and `Adult` on a mutable person.

What came out:

- A plain `insert()` from a consequence was journaled as logical. The listener
  decided "logical" from "a rule is firing". After restore, deleting the trigger
  removed the stated fact too.
- With two adults, only `justifiedBy=1` reached the journal. After restore, the
  fact depended on M1 alone: making A1 a minor removed "adult present" while A2
  was still 30.
- If A1 became a minor *before* the restart, restore failed outright:

      NullPointerException: Cannot invoke "...TruthMaintenanceSystemInternalMatch.getRule()"
      because "activation" is null

That last one is the symptom #65 was written for, a justifier pointing at
nothing, reached by a different road: JOURNAL mode, no compaction, two people.
I rewrote the issue around three problems: the stated insert, the missing
justifications, and dead matches kept by compaction.

The stated insert was a one-line idea: ask the handle, not the context. The TMS
sets a `JUSTIFIED` `EqualityKey` before it propagates, so it's already there in
`objectInserted`. Two red tests, the fix, 691d88b.

## The hook I didn't want

For the missing justifications Claude proposed a `KnowledgeHelperFactory` with a
higher service priority, wrapping `insertLogical`. The experiment worked: it saw
the second call, returning the same handle with no event. It also loaded for
every session in the JVM, journalled or not.

I said no. Replacing a global Drools service to observe one call is the kind of
hook that ends up wrong somewhere else. I asked what events we actually have.

Claude went through them in the source. `matchCancelled` is guarded by
`isQueued()`, so it never reports an already-fired match. `RuleEventListener`
in `kie-internal` has `onDeleteMatch`, which does. And the firing order in
`RuleExecutor` held the answer we needed:

    beforeMatchFired
      knowledgeHelper.setActivation(match)
      consequence.evaluate(...)          // every insertLogical adds a dependency
      knowledgeHelper.reset()            // drops the ones not re-asserted
    afterMatchFired                      // we already listen here

By `afterMatchFired`, the match's logical dependencies are exactly the facts this
firing justifies, the silent second justification included. A second spike
confirmed it, and also that `onDeleteMatch` fires when a modify kills a fired
match but not when someone deletes the logical fact by hand. That second part
matters later, for compaction.

## Into the record

The change landed where I'd hoped at the start: in what the record carries.

    MATCH  id=1  rule=Adult  facts=[1]  justifies=[3]
    MATCH  id=2  rule=Adult  facts=[2]  justifies=[3]

`RuleMatchRecord` gained `justifiedFactHandleIds`, through Chronicle and merged
pages. Restore wires every recorded justification, skips the ones whose match
doesn't re-form, and wires the same live match once per fact (a re-fired match
gets a new id for the same tuple). `drools-journal-core` now depends on
`drools-tms` directly; it used to arrive only in tests, via `drools-engine`.

The Chronicle IT compacts two justifications in SNAPSHOT mode, reopens from disk
and kills one. To be sure it tests the merged page, Claude broke `writeRecord`
on purpose to drop `justifies`. The IT went red, then green again once restored.
457b60d, 200 tests green.

Two things are still open on #65: dead matches in compaction, now with
`onDeleteMatch` as the obvious source, and a suspicion Claude raised at the end.
The `ReplayFilter` is built before logical facts are re-inserted, so a rule that
matches *on* a logical fact may fire again after restore. Nobody has tested that
yet.
