package org.drools.journal.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.drools.journal.api.InsertRecord;
import org.drools.journal.api.JournalRecord;
import org.drools.journal.api.ModifyLambda;
import org.drools.journal.api.ModifyLambdaRegistry;
import org.drools.journal.api.ModifyRecord;
import org.drools.journal.api.ObjectStorageStrategy;
import org.drools.journal.api.RetractRecord;
import org.drools.journal.api.RuleMatchDeleteRecord;
import org.drools.journal.api.RuleMatchRecord;
import org.drools.journal.api.SafepointRecord;
import org.drools.journal.api.UpdateRecord;
import org.drools.journal.core.RestoreEngine.PendingTmsLink;
import org.drools.journal.core.RestoreEngine.ScanResult;

public class ScanCursor {
    private final ModifyLambdaRegistry lambdaRegistry;
	private final ObjectStorageStrategy strategy;
	private final Map<Long, Object> survivingFacts;
	private final Set<PendingTmsLink> pendingTmsLinks;
	private final List<RuleMatchRecord> firedMatches;
	private final Map<Long, RuleMatchRecord> firedMatchesById;
	private long lastRuleMatchId;
	private long lastFactId;

	ScanCursor(final ModifyLambdaRegistry lambdaRegistry,
            final ObjectStorageStrategy strategy) {
				this.lambdaRegistry = lambdaRegistry;
				this.strategy = strategy;
	        survivingFacts = new HashMap<>();
	        firedMatches = new ArrayList<>();
	        pendingTmsLinks = new LinkedHashSet<>();
	        firedMatchesById = new HashMap<>();
    }

	public void move(final JournalRecord record, final String pageId) {
        if (record instanceof SafepointRecord) {
        	// Nothing to do here
        } else if (record instanceof InsertRecord insert) {
            seenFact(insert.factHandleId());
            survivingFacts.put(insert.factHandleId(), strategy.load(insert.payload()));
            if (insert.logical()) {
                addTmsLink(new PendingTmsLink(insert.factHandleId(), insert.justifyingRuleMatchId()));
            }
        } else if (record instanceof UpdateRecord update) {
            seenFact(update.factHandleId());
            // A state change, never a birth. An update of a fact not alive is tolerated only while
            // compaction still drops inserts early and leaves orphan updates behind (spec E3);
            // it becomes an error once compaction follows the lifecycle rule (#84).
            survivingFacts.computeIfPresent(update.factHandleId(), (id, old) -> strategy.load(update.payload()));
        } else if (record instanceof RetractRecord retract) {
            seenFact(retract.factHandleId());
            survivingFacts.remove(retract.factHandleId());
            pendingTmsLinks.removeIf(link -> link.factHandleId() == retract.factHandleId());
        } else if (record instanceof RuleMatchRecord match) {
            firedMatches.add(match);
            firedMatchesById.put(match.id(), match);
            lastRuleMatchId = Math.max(lastRuleMatchId, match.id());
            for (long fact : match.factHandleIds()) {
                seenFact(fact);
            }
            // Every logical fact this firing justified — the only record of a justification
            // added to an already-existing logical fact.
            for (long justified : match.justifiedFactHandleIds()) {
                seenFact(justified);
                addTmsLink(new PendingTmsLink(justified, match.id()));
            }
        } else if (record instanceof RuleMatchDeleteRecord delete) {
            // The match is no longer live: it neither suppresses a re-fire nor justifies anything.
            long id = delete.ruleMatchId();
            firedMatches.removeIf(m -> m.id() == id);
            firedMatchesById.remove(id);
            pendingTmsLinks.removeIf(link -> link.justifyingRuleMatchId() == id);
            lastRuleMatchId = Math.max(lastRuleMatchId, id);
        } else if (record instanceof ModifyRecord modify) {
            seenFact(modify.factHandleId());
            ModifyLambda lambda = lambdaRegistry.lookup(modify.lambdaClassRef());
            Object fact = survivingFacts.get(modify.factHandleId());
            if (fact != null) {
                Object[] params = (Object[]) JavaSerializer.deserialize(modify.parameters());
                lambda.apply(fact, params);
            }
        }

	}

	// Every fact id the journal names, alive or dead, counts: fact ids journaled after a restart
	// continue from the highest one, so they never name an earlier fact.
	private void seenFact(final long factId) {
		lastFactId = Math.max(lastFactId, factId);
	}

	// The first justification is recorded twice (on the logical insert and on its match);
	// the set keeps one link per (fact, match).
	private void addTmsLink(final PendingTmsLink link) {
		pendingTmsLinks.add(link);
	}

	public ScanResult getScanResult() {
		return new ScanResult(survivingFacts, firedMatches, new ArrayList<>(pendingTmsLinks), firedMatchesById,
				lastRuleMatchId, lastFactId);
	}
}