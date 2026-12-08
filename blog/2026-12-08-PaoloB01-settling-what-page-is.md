---
layout: post
title: "Settling what a page is, once"
date: 2026-12-08
type: phase-update
entry_type: note
subtype: diary
projects: [drools-journal]
tags: [compaction, snapshot, chronicle, adr, testing]
---

Last entry I filed #75 instead of fixing it. `InMemoryJournalStorage.buildIndex()`
looked like it would keep a merged page alive once SNAPSHOT merged it a second
time, but I'd only read the code. This time I wanted the failing test first.

## Two cycles, one red test

Claude wrote it in `CompactionCoordinatorTest`: two pages, a SNAPSHOT cycle,
note the merged page `m1`, a third page, a second cycle. `m1` should end up
retired. It didn't:

    Expecting ArrayList:
      ["0", "1", "2"]
    to contain:
      ["m-d27d88b5-…"]

The ordinary pages were retired; the first merged page wasn't. That matched last
time's trace exactly. A commit only looked at pages logged since the previous
commit, and `m1` had already moved to the live list.

The fix was to stop keeping two lists. `buildIndex()` now has one live list and
splices every commit over all of it, as Chronicle's `CatalogIndex` does:

    if (record instanceof CompactionCommitRecord cc) {
        livePageIds = spliceIntoIndex(livePageIds, cc.mergedPageId(), cc.replacedPageIds());
        retiredPageIds.addAll(List.of(cc.replacedPageIds()));
    } else if (record instanceof PageRecord pr) {
        livePageIds.add(pr.pageId());
    }

The splice is a private copy of Chronicle's. Core can't depend on the Chronicle
module, and fifteen duplicated lines in a test double seemed an honest price.

## The Chronicle test that failed for the wrong reason

Last entry ended on "run the same scenario against both backends", so we did:
a new `ChronicleJournalledKieSessionIT` with two `compactNow()` calls, a reopen
from disk and a restore. Claude expected it to pass straight away, since
`CatalogIndex` was already correct.

It failed on the first check after cycle 1:

    Expected size: 1 but was: 2 in:
    ["m-c12aa962-…", "2"]

Cycle 1 had worked. The extra `"2"` was the open page the session was about to
write into. Claude's test assumed what the InMemory test assumes, one live page
after a full merge. Chronicle disagrees, because it registers a page in the
catalog the moment it opens it:

    private void roll() {
        // ...
        activePageQueue = openQueue(pageDir(rootDir, currentPageId));
        catalogWriter.pageCreated(pageIdCounter);
    }

InMemory writes its `PageRecord` only at the safepoint. So `livePageIds()` means
"sealed pages" in one backend and "sealed pages plus the one being written" in
the other. No data is at risk today: `scanLiveness()` drops the trailing open
page, so it never becomes a merge candidate.

Claude wanted to treat it as a fresh design question and file a discussion
issue. I was sure we'd been here before.

## We had been here before

Claude searched the blog, the ADRs and the issues. The answer was in the
2026-09-04 entry, "The Scan That Saw Too Much":

> Safepoints are the only page boundary. A `PageRecord` in the catalog means
> the page is sealed. If it's not in the catalog, the scanner doesn't see it.
> One mechanism, one meaning.

The same entry closed with a task: check that Chronicle's creation-time
`pageCreated` and InMemory's sealing-time `PageRecord` don't diverge. "That's
the next session's first task." The next session, recorded in #56, answered a
different question, whether compaction commits wait for a safepoint, and
concluded "there is no InMemory/Chronicle divergence here after all". That
conclusion leaned on "catalog-visible = sealed", which only InMemory honours.

Further back, ADR-0001 kept size-based rolling and made the physical page the
compaction unit, and ADR-0003 described three levels of page. Neither had been
marked as superseded. Three documents gave three answers, and the code followed
two of them.

## One logical page, one physical page

I don't want to design multi-page support now. It exists only in fragments: the
size and count roll strategies sit in the API with no users, and
`InMemoryJournalStorage.rollPage()` has no callers. So the rule for now is
plain. One logical page is one physical page: a page is one safepoint interval,
closed only by a safepoint, and the catalog lists it only once it's sealed.

Claude proposed opening the Chronicle issue first and writing the ADR later.
I wanted the ADR straight away. We'd come back to this question several times,
and a blog entry plainly hadn't been enough to keep it closed. ADR-0005 states
it in six rules. ADR-0001's status line now points to it, the 2026-05-27 idea is
parked, and DESIGN.md no longer presents size-based rolling as supported. Making
Chronicle comply is #78.

The Chronicle test now checks only merged pages, with a comment pointing at #78.
Once Chronicle registers pages at the safepoint, the strict check can return.

## Small corrections along the way

Claude's memory still listed `ChroniclePageRetirementIT` as a known flake.
I thought it had been fixed, and it had: PR #60, on 2026-10-02, after
`spliceIntoIndex` turned out to match pages by order while the replaced ids came
from a `Set.of(...)`. The stale note is gone. The same randomised order now
reaches the retired list in both backends, so nothing should rely on it.

Halfway through I switched the conversation with Claude to Italian. Long
technical explanations cost me less to read in my own language, and the
difference showed. Code, commits and these entries stay in English. I also asked
Claude to explain long commands before running them; I'd been rejecting tool
calls because I couldn't tell at a glance what they did.

PR #79 is merged into `epic-snapshot-mode` with 182 tests green, and #75 is
closed by hand, again. What I want to look at next isn't code. The epic has
grown too wide to be a useful unit of work, and I'd rather fix that before
picking up #65.
