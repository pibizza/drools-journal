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

import org.drools.journal.api.DurableSessionOption;
import org.drools.journal.api.JournalStorage;
import org.drools.journal.api.ModifyLambdaRegistry;
import org.drools.journal.api.ObjectStorageMode;
import org.drools.journal.api.ObjectStorageStrategy;
import org.drools.journal.api.RuleMatchRecord;
import org.drools.journal.core.RestoreEngine.ScanResult;
import org.drools.base.RuleBase;
import org.drools.core.SessionConfiguration;
import org.drools.core.common.InternalWorkingMemory;
import org.drools.core.common.InternalWorkingMemoryEntryPoint;
import org.drools.core.common.TruthMaintenanceSystem;
import org.drools.core.common.TruthMaintenanceSystemFactory;
import org.drools.core.rule.consequence.InternalMatch;
import org.drools.kiesession.factory.RuntimeComponentFactoryImpl;
import org.drools.kiesession.rulebase.InternalKnowledgeBase;
import org.kie.api.KieBase;
import org.kie.api.runtime.Environment;
import org.kie.api.runtime.rule.FactHandle;
import org.kie.api.runtime.rule.Match;
import org.kie.internal.event.rule.RuleEventListener;
import org.kie.internal.event.rule.RuleEventManager;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public class JournalledRuntimeComponentFactory extends RuntimeComponentFactoryImpl {

    @Override
    public InternalWorkingMemory createStatefulSession(final RuleBase ruleBase,
                                                       final Environment environment,
                                                       final SessionConfiguration sessionConfig,
                                                       final boolean fromPool) {
        DurableSessionOption opt = environment != null
                ? (DurableSessionOption) environment.get(DurableSessionOption.PROPERTY_NAME)
                : null;
        if (opt == null) {
            return super.createStatefulSession(ruleBase, environment, sessionConfig, fromPool);
        }
        return createJournalledSession(ruleBase, environment, sessionConfig, fromPool, opt);
    }

    private InternalWorkingMemory createJournalledSession(final RuleBase ruleBase,
                                                          final Environment environment,
                                                          final SessionConfiguration sessionConfig,
                                                          final boolean fromPool,
                                                          final DurableSessionOption opt) {
        JournalStorage storage = opt.getJournalStorage();
        ObjectStorageStrategy strategy = buildStrategy(opt);
        InternalKnowledgeBase kbase = (InternalKnowledgeBase) ruleBase;

        if (!fromPool && kbase.getSessionPool() != null) {
            return (InternalWorkingMemory) kbase.getSessionPool().newKieSession(sessionConfig);
        } 
        JournalledKieSession session = new JournalledKieSession(
                kbase.nextWorkingMemoryCounter(), kbase, true, sessionConfig, environment, storage);

        if (sessionConfig.isKeepReference()) {
            kbase.addStatefulSession(session);
        }

        // Every session starts on a fresh page: work left unsealed by a previous session
        // (crash or close without fireAllRules) is never restored nor resumed (ADR-0006).
        storage.discardUnsealed();

        JournallingRuntimeEventListener listener =
                new JournallingRuntimeEventListener(storage, strategy);

        // the session is restored at startup; the restore tells the listener which journal
        // ids the re-formed matches carry
        if (!storage.isEmpty()) {
            restore(session, storage, opt.getModifyLambdaRegistry(), strategy, listener);
        }

        // the listener generates the events that are stored in the journal
        // so it has to be attached AFTER the session is restored
        session.addEventListener((org.kie.api.event.rule.RuleRuntimeEventListener) listener);
        session.addEventListener((org.kie.api.event.rule.AgendaEventListener) listener);
        ((RuleEventManager) session).addEventListener((RuleEventListener) listener);
        
        // Hook for DRL precompiler: enables delta-based modify capture via journal.stageModify()
        if (hasJournalGlobal(kbase)) {
            session.setGlobal("journal", listener);
        }

        //setup of compaction coordinator, the component in charge of compacting the journal
        Duration interval = opt.getCompactionInterval();
        CompactionCoordinator coordinator =
                new CompactionCoordinator(storage, interval, opt.getDurabilityMode());
        if (!interval.isZero()) {
            coordinator.start();
        }
        session.setCompactionCoordinator(coordinator);

        return session;
    }

    // checks if the global "journal" is declared in a DRL
    // if declared, the DRL has been rewritten by the precompiler and we need to hook the listener
    private static boolean hasJournalGlobal(final KieBase kbase) {
        for (var pkg : kbase.getKiePackages()) {
            for (var global : pkg.getGlobalVariables()) {
                if ("journal".equals(global.getName())) {
                    return true;
                }
            }
        }
        return false;
    }

    private static ObjectStorageStrategy buildStrategy(final DurableSessionOption opt) {
        if (opt.getObjectStorageMode() == ObjectStorageMode.EXTERNAL_REF) {
            return new ExternalRefStrategy(opt.getExternalRefKeySupplier(), opt.getExternalRefLoader());
        }
        return new EmbedStrategy();
    }

    private static void restore(final JournalledKieSession session,
                                final JournalStorage storage,
                                final ModifyLambdaRegistry registry,
                                final ObjectStorageStrategy strategy,
                                final JournallingRuntimeEventListener listener) {
        RestoreEngine.ScanResult scanResult = extractRecordsFromJournal(storage, registry, strategy);
        Map<Long, FactHandle> oldToNew = insertNonLogicalFacts(session, scanResult);
        ReplayFilter replayFilter = new ReplayFilter(translate(scanResult.firedMatches(), oldToNew));
        TruthMaintenanceSystem tms = scanResult.pendingTmsLinks().isEmpty() ? null : getTms(session);
        Map<Long, Set<Match>> wired = new HashMap<>();
        // Logical facts come back only through their justifying matches, and a fired match may
        // itself stand on a logical fact (rule chaining). So: re-form the matches, wire the
        // justifications whose match now exists, and repeat while that brings new logical facts
        // in — each round's filter knows the handles of the logical facts wired so far, so the
        // matches standing on them are rejected too, not fired again.
        while (true) {
            regenerateMatchObjects(session, replayFilter);
            if (tms == null || !wireTms(tms, scanResult, oldToNew, replayFilter, wired)) {
                break;
            }
            replayFilter.retarget(translate(scanResult.firedMatches(), oldToNew));
        }
        listener.resumeAfterRestore(journalIdsByHandle(oldToNew), scanResult.lastFactId(),
                replayFilter.rejectedMatchIds(), scanResult.lastRuleMatchId());
    }

    // The restored facts, stated and logical, keyed the way the journalling listener sees them:
    // the new session's fact handle id, mapped back to the fact's journal id.
    private static Map<Long, Long> journalIdsByHandle(final Map<Long, FactHandle> oldToNew) {
        Map<Long, Long> journalIds = new HashMap<>();
        oldToNew.forEach((journalId, handle) -> journalIds.put(handle.getId(), journalId));
        return journalIds;
    }

    // we extract the existing records from the journal
	private static ScanResult extractRecordsFromJournal(final JournalStorage storage,
			final ModifyLambdaRegistry registry, final ObjectStorageStrategy strategy) {
		return new RestoreEngine(storage, registry, strategy).scan();
	}

	// we insert non-logical facts 
	// we also create a map from the ids saved in the journal to the fact handles in memory after restoring
    private static Map<Long, FactHandle> insertNonLogicalFacts(final JournalledKieSession session,
                                                               final RestoreEngine.ScanResult scanResult) {
        Set<Long> logicalIds = new HashSet<>();
        for (RestoreEngine.PendingTmsLink link : scanResult.pendingTmsLinks()) {
            logicalIds.add(link.factHandleId());
        }
        Map<Long, FactHandle> oldToNew = new HashMap<>();
        for (Map.Entry<Long, Object> entry : scanResult.survivingFacts().entrySet()) {
            if (!logicalIds.contains(entry.getKey())) {
                oldToNew.put(entry.getKey(), session.insert(entry.getValue()));
            }
        }
        return oldToNew;
    }

    // The fired matches expressed in the restored session's fact handle ids. A match referencing
    // a fact not (yet) restored is left out: its tuple cannot form, and once the fact is wired the
    // next translation includes it.
    private static List<RuleMatchRecord> translate(final List<RuleMatchRecord> firedMatches,
                                                   final Map<Long, FactHandle> oldToNew) {
        List<RuleMatchRecord> translatedMatches = new ArrayList<>(firedMatches.size());
        for (RuleMatchRecord record : firedMatches) {
            long[] newIds = translateIds(record.factHandleIds(), oldToNew);
            if (newIds != null) {
                translatedMatches.add(new RuleMatchRecord(record.id(), record.packageName(), record.ruleName(), newIds));
            }
        }
        return translatedMatches;
    }

    // null when some fact is not restored (yet)
    private static long[] translateIds(final long[] oldIds, final Map<Long, FactHandle> oldToNew) {
        long[] newIds = new long[oldIds.length];
        for (int i = 0; i < oldIds.length; i++) {
            FactHandle handle = oldToNew.get(oldIds[i]);
            if (handle == null) {
                return null;
            }
            newIds[i] = handle.getId();
        }
        return newIds;
    }

    // Re-forms the matches: those already fired before the restart are rejected (and thereby
    // consumed — they do not come back on later fireAllRules calls); the rejected Match objects
    // are what the TMS wiring and the journalling listener need.
	private static void regenerateMatchObjects(final JournalledKieSession session, ReplayFilter replayFilter) {
		session.fireAllRules(replayFilter);
	}

	// Restores every recorded justification of the surviving logical facts whose match has
	// re-formed so far; called once per regeneration round, with the justifications already
	// wired. A recorded justifier that died before the restart (its tuple no longer matches) is
	// never wired, and the fact stands on its other justifications. The same live match is wired
	// once per fact — a match that re-fired may be recorded under several ids for the same rule
	// and tuple. Returns whether a logical fact was inserted for the first time (its handle now
	// in oldToNew), i.e. whether another round may re-form further matches.
    private static boolean wireTms(final TruthMaintenanceSystem tms,
                                   final RestoreEngine.ScanResult scanResult,
                                   final Map<Long, FactHandle> oldToNew,
                                   final ReplayFilter replayFilter,
                                   final Map<Long, Set<Match>> wired) {
        boolean newLogicalFact = false;
        for (RestoreEngine.PendingTmsLink link : scanResult.pendingTmsLinks()) {
            RuleMatchRecord justifier = scanResult.firedMatchesById().get(link.justifyingRuleMatchId());
            if (justifier == null) {
                continue;
            }
            long[] newIds = translateIds(justifier.factHandleIds(), oldToNew);
            if (newIds == null) {
                continue;
            }
            Match cachedMatch = replayFilter.getCachedMatch(
                    justifier.packageName(), justifier.ruleName(), newIds);
            if (cachedMatch == null) {
                continue;
            }
            Set<Match> factJustifiers = wired.computeIfAbsent(link.factHandleId(),
                    k -> Collections.newSetFromMap(new IdentityHashMap<>()));
            if (factJustifiers.add(cachedMatch)) {
                Object logicalObject = scanResult.survivingFacts().get(link.factHandleId());
                FactHandle handle = tms.insertPositive(logicalObject, (InternalMatch) cachedMatch);
                if (oldToNew.putIfAbsent(link.factHandleId(), handle) == null) {
                    newLogicalFact = true;
                }
            }
        }
        return newLogicalFact;
    }

	private static TruthMaintenanceSystem getTms(final JournalledKieSession session) {
		InternalWorkingMemoryEntryPoint defaultEP =
                (InternalWorkingMemoryEntryPoint) session.getDefaultEntryPoint();
        TruthMaintenanceSystem tms =
                TruthMaintenanceSystemFactory.get().getOrCreateTruthMaintenanceSystem(defaultEP);
		return tms;
	}

    @Override
    public int servicePriority() {
        return 1;
    }
}
