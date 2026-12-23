---
layout: post
title: "Putting a match's death on record"
date: 2026-12-23
type: phase-update
entry_type: note
subtype: diary
projects: [drools-journal]
tags: [tms, restore, compaction, drools-events, replay-filter]
---

Point 3 of #65 said compaction keeps dead `RuleMatchRecord`s. A match counts as
dead only when one of its facts is retracted, so a match killed by a modify is
carried forever. The handover I left myself said: add a journal record "match M
is dead". Before writing it I asked Claude why we needed a new record at all.

## Why the journal can't tell

Claude's answer was that compaction only sees records, and a modify leaves just
a snapshot of the fact. Then it proposed a shortcut: treat an update as delete
plus insert, so any `MATCH` followed by a newer `INSERT` of the same fact is
superseded. No new record.

I liked it, because in SNAPSHOT mode a modify is exactly that. Then property
reactivity broke it. Take `Adult: Person(age >= 18)` and fact A at 20:

| Update | What Drools does | Journal after the update |
|---|---|---|
| age → 15 | match dies | `INSERT id=1 (A:15)` |
| age → 25, props = `name` | match untouched, still fired | `INSERT id=1 (A:25)` |

Two different truths, identical records. I pointed out this is solvable in
principle: compare the update's modification mask with the pattern's watched
properties. True, and Claude agreed, then added the case that sinks it:

    rule "Adult"
    when
        Person(age >= 18)
        not String(this == "alarm")

Inserting `"alarm"` kills the match, and the journal shows an `INSERT` of a fact
that isn't in the tuple at all. `exists` and `accumulate` do the same. At that
point I stopped. The journal's whole idea is to record what the engine tells us,
not to rebuild the engine inside compaction.

## The only signal

We wrote a spike that hooks all three listener interfaces at once and prints
every callback, each `Match` tagged with its object identity. The result was
cleaner than I expected:

- `onBeforeMatchFire` / `onAfterMatchFire` add nothing over the agenda events;
- `onUpdateMatch` is `matchCreated` on the same object, said explicitly;
- `onDeleteMatch` is the only callback that reports the death of a match that
  already fired. `matchCancelled` covers only matches that never fired.

It also stays quiet exactly where it should: an explicit delete of a logical
fact (the justifier is still alive) and a modify of an unwatched property.

One detour: Claude's first version of the "queued match killed before firing"
case used `drools.update(handle, o)` inside a consequence, and the rule then
fired on a person aged 10. The update never reached the network. A plain
`delete` made the case work. I still don't know why that update was ignored.

So: a new `RuleMatchDeleteRecord(ruleMatchId)`, written from `onDeleteMatch`.
Drools keeps the same `Match` object when a tuple fires again, so the listener
maps `Match → journal id`. A re-fire first deletes the previous id, and every
live match has exactly one live `MATCH` in the journal. One existing golden test
changed: `CloseTicket` closes its own ticket, and the journal now shows its
match dying right after it fires.

## A filter that worked by coincidence

Restore is where it got interesting. Reading `restore()`, Claude flagged that
`session.setReplayFilter(...)` is called once and `fireAllRules()` uses the
filter forever. The filter is keyed by `(rule, fact ids)`, with no notion of
time. The spike showed a match rejected by the filter is consumed like a fired
one, so the filter has nothing left to do after the restore. The real-restore
test confirmed the damage:

| After restore | Live session | Restored session |
|---|---|---|
| A: 20 → 25 | fires 1 | fires 0 |
| A: 20 → 15 → 25 | 0, then 1 | 0, then 0 |

Once a tuple had fired, it never fired again for the rest of that session. Now
the filter is used only to re-form the matches.

Taking it away exposed something it had been hiding. A rule matching a logical
fact (`Adult` inserts `"adult present"`, `Greet` matches it) fired again after
restore. Logical facts come back last, in `wireTms`, after the regeneration
`fireAllRules`, so nothing rejects the matches standing on them. The persistent
filter used to catch them, but only by luck: `oldToNew` has no entry for logical
facts, so the filter fell back to their old ids, which happened to equal the new
ones. Restore now re-forms in rounds: fire with the filter, wire the
justifications whose match exists, retarget the filter with the newly restored
logical facts, and repeat until nothing new is wired.

Setting up the restore tests, Claude also noticed that `nextActivationId`
starts at 0 in every new listener. After a restart the first fire wrote
`MATCH id=1` again, on a different fact. Harmless while nothing referred back to
match ids. Fatal once `MATCH-DELETE id=1` exists. Ids now continue from the
highest one in the journal.

## Compaction, finally

That part was small. A `MATCH` is dead if a `RuleMatchDeleteRecord` names it, and
pages holding deletes count them as overhead. The open question was a delete in
a merged run whose `MATCH` sits in an earlier page outside the run: dropping it
would bring the match back to life. It is carried in that case. I agreed to this
provisionally. Looking at it showed that `RetractRecord`s are never carried
either, which may already resurrect facts in the same situation. That one goes
in `IDEAS.md` with two other suspicions, to look at right after #65.

The commit is `8ea33fe`: 21 files, five new golden tests on the write side and
five on restore, and a SNAPSHOT spec whose A.3 now says the opposite of what it
said in October. It promised no TMS and no exact replay suppression, and the
mode now provides both.
