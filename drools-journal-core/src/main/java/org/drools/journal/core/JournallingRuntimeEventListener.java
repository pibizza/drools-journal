/*
 * Copyright (c) 2026 Drools Journal Authors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *   http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package org.drools.journal.core;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

import org.drools.core.common.EqualityKey;
import org.drools.core.common.InternalFactHandle;
import org.drools.journal.api.JournalStorage;
import org.drools.journal.api.ObjectStorageStrategy;
import org.drools.tms.LogicalDependency;
import org.drools.tms.agenda.TruthMaintenanceSystemInternalMatch;
import org.drools.tms.beliefsystem.BeliefSet;
import org.kie.api.event.rule.AfterMatchFiredEvent;
import org.kie.api.event.rule.AgendaEventListener;
import org.kie.api.event.rule.AgendaGroupPoppedEvent;
import org.kie.api.event.rule.AgendaGroupPushedEvent;
import org.kie.api.event.rule.BeforeMatchFiredEvent;
import org.kie.api.event.rule.MatchCancelledEvent;
import org.kie.api.event.rule.MatchCreatedEvent;
import org.kie.api.event.rule.ObjectDeletedEvent;
import org.kie.api.event.rule.ObjectInsertedEvent;
import org.kie.api.event.rule.ObjectUpdatedEvent;
import org.kie.api.event.rule.RuleFlowGroupActivatedEvent;
import org.kie.api.event.rule.RuleFlowGroupDeactivatedEvent;
import org.kie.api.event.rule.RuleRuntimeEventListener;
import org.kie.api.runtime.rule.Match;
import org.kie.internal.event.rule.RuleEventListener;

public class JournallingRuntimeEventListener
        implements RuleRuntimeEventListener, AgendaEventListener, RuleEventListener {

    private static final long[] NO_IDS = new long[0];

    private final JournalStorage journal;
    private final ObjectStorageStrategy strategy;
    // Journal id of the latest firing of every live fired match. Drools keeps the same Match
    // object when a tuple fires again (a modify that leaves it true) and creates a new one once
    // the match is deleted, so object identity is the key. A match leaves the map when the
    // engine deletes it.
    private final Map<Match, Long> firedMatchIds = new IdentityHashMap<>();
    private long currentActivationId = -1L;
    private long nextActivationId = 0L;
    private String pendingLambdaClassRef;
    private Object[] pendingParams;

    JournallingRuntimeEventListener(final JournalStorage journal, final ObjectStorageStrategy strategy) {
        this.journal = journal;
        this.strategy = strategy;
    }

    // Called once after a restore, before the listener is attached: the matches re-formed by the
    // restore keep their journal id (their deletion or re-firing must name it), and new match ids
    // continue after the highest one in the journal.
    void resumeAfterRestore(final Map<Match, Long> restoredMatchIds, final long lastRuleMatchId) {
        firedMatchIds.putAll(restoredMatchIds);
        nextActivationId = lastRuleMatchId;
    }

    // --- RuleRuntimeEventListener ---

    // A fact is logical when the TMS justified it (insertLogical), not merely because a rule is
    // firing: a plain insert() from a consequence is a stated fact. The TMS sets the JUSTIFIED
    // EqualityKey before propagating the insert, so it is already visible here; the firing
    // activation is only needed to name the justifying match.
    @Override
    public void objectInserted(final ObjectInsertedEvent event) {
        InternalFactHandle handle = (InternalFactHandle) event.getFactHandle();
        if (isJustified(handle) && currentActivationId >= 0) {
            journal.insertLogical(handle.getId(), strategy.store(event.getObject(), handle), currentActivationId);
        } else {
            journal.insert(handle.getId(), strategy.store(event.getObject(), handle));
        }
    }

    private static boolean isJustified(final InternalFactHandle handle) {
        EqualityKey key = handle.getEqualityKey();
        return key != null && key.getStatus() == EqualityKey.JUSTIFIED;
    }

    public void stageModify(final String lambdaClassRef, final Object[] params) {
        pendingLambdaClassRef = lambdaClassRef;
        pendingParams = params;
    }

    @Override
    public void objectUpdated(final ObjectUpdatedEvent event) {
        InternalFactHandle handle = (InternalFactHandle) event.getFactHandle();
        if (pendingLambdaClassRef != null) {
            journal.modify(handle.getId(), pendingLambdaClassRef, JavaSerializer.serialize(pendingParams));
            pendingLambdaClassRef = null;
            pendingParams = null;
        } else {
            journal.insert(handle.getId(), strategy.store(event.getObject(), handle));
        }
    }

    @Override
    public void objectDeleted(final ObjectDeletedEvent event) {
        InternalFactHandle handle = (InternalFactHandle) event.getFactHandle();
        journal.retract(handle.getId());
    }

    // --- AgendaEventListener ---

    @Override
    public void beforeMatchFired(final BeforeMatchFiredEvent event) {
        // If a consequence exception propagates uncaught, afterMatchFired never fires and currentActivationId
        // is left stale — acceptable because an uncaught consequence exception leaves the session unusable.
        currentActivationId = ++nextActivationId;
    }

    // A match that fires again supersedes its previous firing: the previous journal id is deleted
    // first, so every live match has exactly one live RuleMatchRecord.
    @Override
    public void afterMatchFired(final AfterMatchFiredEvent event) {
        Match match = event.getMatch();
        long[] ids = match.getFactHandles().stream()
                .mapToLong(h -> ((InternalFactHandle) h).getId())
                .toArray();
        try {
            Long previous = firedMatchIds.put(match, currentActivationId);
            if (previous != null) {
                journal.ruleMatchDelete(previous);
            }
            journal.ruleMatch(currentActivationId,
                    match.getRule().getPackageName(),
                    match.getRule().getName(), ids,
                    justifiedFactHandleIds(match));
        } finally {
            currentActivationId = -1L;
        }
    }

    // afterMatchFired runs after the consequence and after the knowledge helper has dropped the
    // justifications not re-asserted, so the match's logical dependencies are exactly the logical
    // facts this firing justifies — including those that only gained a further justification and
    // therefore produced no objectInserted event.
    @SuppressWarnings({"rawtypes", "unchecked"})
    private static long[] justifiedFactHandleIds(final Match match) {
        if (!(match instanceof TruthMaintenanceSystemInternalMatch tmsMatch)
                || tmsMatch.getLogicalDependencies() == null) {
            return NO_IDS;
        }
        List<Long> ids = new ArrayList<>();
        for (LogicalDependency dep = (LogicalDependency) tmsMatch.getLogicalDependencies().getFirst();
             dep != null; dep = (LogicalDependency) dep.getNext()) {
            ids.add(((BeliefSet) dep.getJustified()).getFactHandle().getId());
        }
        return ids.stream().mapToLong(Long::longValue).toArray();
    }

    // --- RuleEventListener ---

    // The engine deleted a match: its tuple stopped holding (a modify, a retract, a negated fact
    // arriving). It is not called for an explicit delete of a logical fact the match justified —
    // the match is still alive. A match that never fired has no journal id and is ignored.
    @Override
    public void onDeleteMatch(final Match match) {
        Long id = firedMatchIds.remove(match);
        if (id != null) {
            journal.ruleMatchDelete(id);
        }
    }

    @Override public void matchCreated(final MatchCreatedEvent event) {}
    @Override public void matchCancelled(final MatchCancelledEvent event) {}
    @Override public void agendaGroupPopped(final AgendaGroupPoppedEvent event) {}
    @Override public void agendaGroupPushed(final AgendaGroupPushedEvent event) {}
    @Override public void beforeRuleFlowGroupActivated(final RuleFlowGroupActivatedEvent event) {}
    @Override public void afterRuleFlowGroupActivated(final RuleFlowGroupActivatedEvent event) {}
    @Override public void beforeRuleFlowGroupDeactivated(final RuleFlowGroupDeactivatedEvent event) {}
    @Override public void afterRuleFlowGroupDeactivated(final RuleFlowGroupDeactivatedEvent event) {}

    // Package-private — used by tests to simulate an active activation context
    void setCurrentActivationId(final long id) {
        this.currentActivationId = id;
    }

    void clearCurrentActivationId() {
        this.currentActivationId = -1L;
    }
}
