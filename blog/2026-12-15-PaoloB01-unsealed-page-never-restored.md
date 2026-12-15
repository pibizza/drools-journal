---
layout: post
title: "An unsealed page is never restored"
date: 2026-12-15
type: phase-update
entry_type: note
subtype: diary
projects: [drools-journal]
tags: [restore, chronicle, adr, workflow, testing]
---

Last entry ended on the epic. I didn't want to redesign it; I wanted less of it.
I work on this alone, and the epic branch, the journal header and the "Closes
doesn't close" routine were overhead nobody read. So now it's one branch per
issue, PRs into `main`, and #38 stays as a checklist. Claude merged
`epic-snapshot-mode` into `main` (#80) and we deleted twenty merged branches.

The first version of the new rule sent docs straight to `main`. GitHub took the
push and then told me about it:

    remote: Bypassed rule violations for refs/heads/main:
    remote: - Changes must be made through a pull request.

`main` is protected and I'm an admin, so it went through anyway. Rather than
loosen the rule, I moved the docs onto the issue branch: handovers and blog
entries travel with the issue's PR. Issues are meant to fit in a day, so that's
where they belong.

## "Live pages", one more time

#78 was supposed to be small: make Chronicle list only sealed pages in its
catalog, as ADR-0005 says. Before touching it I wanted the concept settled,
because "live page" had been hanging since September.

Claude went through every reader of the page index and came back with a
correction to something it had told me twice, that no data was at risk. For
compaction that held. For restore it didn't:

    // RestoreEngine.scan()
    cursor.move(scanner.next(), scanner.currentPageId());   // applies every record
    // Trailing records after the last safepoint are silently discarded.   ← not true any more

The buffer that made that comment true was removed in August, on the assumption
that `scan()` only returns sealed pages. Chronicle's open page sits in the
catalog, so `scan()` reads it.

## What the original spec said

I asked Claude to go back to the original design. It wasn't in the repo, only
in Mark Proctor's gist. Two sentences settled it:

> A rollback on restore discards all records written after the most recent
> `SafepointRecord`. (§3.5)

> If the final page is incomplete … all records after the last
> `SafepointRecord` are discarded and the session is restored to that
> checkpoint. (§8.2)

The same spec also explained why we kept circling pages. §9.4 allows size and
count rolls, then says "the invariant that every page boundary is a
`SafepointRecord` is guaranteed". A safepoint forces a roll; a size roll isn't a
safepoint. The implication only runs one way, and ADR-0005 had just removed the
other direction.

So I wrote it down as the rule the code has to meet, always: an unsealed page is
never restored. ADR-0006 makes the storage responsible (the catalog lists only
sealed pages, every session starts on a fresh page) and has `RestoreEngine`
check again by discarding records after the last safepoint. The spec now lives
in `specs/2026-04-09-original-design-spec.md`, verbatim, with a header listing
where later ADRs override it, and CLAUDE.md points at it. I'm not hunting for
it again.

## A test that passed by accident

We wrote four tests first. Three failed on Chronicle as expected, one of them
showing the leak directly: a restored session held `[1, 2]`, and `2` had never
been followed by `fireAllRules()`. The fourth, the same restart on InMemory,
passed.

It shouldn't have. Claude traced it: session 2 kept writing into the page with
session 1's unsealed insert, and its safepoint sealed both. But session 2's new
insert got the same fact handle id as the abandoned one, so restore overwrote it
and the leak vanished from the result. We dropped the new insert and kept only
`fireAllRules()` in session 2. The test went red, as it should.

That collision is also the best argument for the second half of ADR-0006. A
resumed record doesn't just come back; it can clash with the new session's ids.

## The catalog as the only source of truth

Starting on a fresh page needs a page id that never reuses an orphan's. Claude's
first version took the maximum over the page directories on disk and the ids in
the catalog. I asked why not take the last id from the catalog and delete
anything beyond it. If a page isn't in the catalog it isn't sealed, so it can go.

That's what we kept:

    int pageId = index.highestPageCounter() + 1;
    deleteUnsealedPages(rootDir, pageId);

Claude added two details. `highestPageCounter()` counts retired pages too, so a
deleted page's id is never reused, and it now starts at `-1`, so an empty
catalog no longer looks like "only page 0 sealed". And deleting on open assumes
one writer per journal, which the javadoc now says. The catalog event is
`pageSealed` instead of `pageCreated`, because that's what it means now.

The test for `discardUnsealed()` on a reused storage came after its
implementation, so Claude disabled the method in both backends to check the test
could fail at all. It did, on both.

## The fake storage I didn't want

For the restore-side check, Claude proposed a `LeakyStorage`: a subclass of
`InMemoryJournalStorage` whose `scan()` appends records it shouldn't. I asked
what that was. A reasonable test double with an unreasonable name, simulating a
whole storage to change one method. We went simpler: `RestoreEngine` got a
package-private `scan(JournalScanner)`, and the test hands it a plain sequence
of records.

That check broke an existing test straight away. It built a merged page by hand
with no safepoint at the end. Real compaction always appends one; nothing said
it had to. Now the `writeMergedPage` javadoc and ADR-0006 do: every sealed page,
session or merged, ends with a `SafepointRecord`.

#78 is one commit across seventeen files, with 191 tests green. Claude's draft
message carried a `BREAKING CHANGE` footer for the renamed catalog event. I took
it out: this is an experimental project, and nobody has a Chronicle catalog to
break.
