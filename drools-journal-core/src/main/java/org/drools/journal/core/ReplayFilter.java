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

import org.drools.journal.api.RuleMatchRecord;
import org.kie.api.runtime.rule.AgendaFilter;
import org.kie.api.runtime.rule.FactHandle;
import org.kie.api.runtime.rule.Match;

import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;

// Used only by the restore, for the fireAllRules rounds that re-form the matches: a rejected
// match is consumed like a fired one (it does not come back on a later fireAllRules), so the
// filter must not stay installed — it would also suppress legitimate re-fires of the same tuple.
// NOT thread-safe — used on a single-threaded session
public class ReplayFilter implements AgendaFilter {

    // Journal id of the live fired match for each key; the highest id wins if a journal written
    // before matches were deleted holds several firings of the same tuple.
    private final Map<MatchKey, Long> firedMatchIds = new HashMap<>();
    private final Map<MatchKey, Match> matchCache = new HashMap<>();
    private final Map<Match, Long> rejectedMatchIds = new IdentityHashMap<>();

    public ReplayFilter(final Collection<RuleMatchRecord> records) {
        retarget(records);
    }

    // Replaces the fired matches to reject (records already translated to the session's fact
    // handle ids), keeping the matches rejected so far — used between regeneration rounds, as
    // restored logical facts make more fired matches translatable.
    void retarget(final Collection<RuleMatchRecord> records) {
        firedMatchIds.clear();
        for (RuleMatchRecord r : records) {
            firedMatchIds.merge(new MatchKey(r.packageName(), r.ruleName(), r.factHandleIds()), r.id(), Math::max);
        }
    }

    @Override
    public boolean accept(final Match match) {
        List<? extends FactHandle> handles = match.getFactHandles();
        long[] ids = new long[handles.size()];
        for (int i = 0; i < handles.size(); i++) {
            ids[i] = handles.get(i).getId();
        }
        MatchKey key = new MatchKey(match.getRule().getPackageName(), match.getRule().getName(), ids);
        Long journalId = firedMatchIds.get(key);
        if (journalId != null) {
            matchCache.put(key, match);
            rejectedMatchIds.put(match, journalId);
            return false;
        }
        return true;
    }

    // The re-formed matches that were already fired before the restart, with their journal id:
    // the engine reports their later deletion or re-firing on these very objects.
    Map<Match, Long> rejectedMatchIds() {
        return rejectedMatchIds;
    }

    Match getCachedMatch(final String packageName, final String ruleName, final long[] newIds) {
        return matchCache.get(new MatchKey(packageName, ruleName, newIds));
    }

    private record MatchKey(String packageName, String ruleName, long[] factHandleIds) {

        @Override
        public boolean equals(final Object obj) {
            if (this == obj) return true;
            if (!(obj instanceof MatchKey other)) return false;
            return packageName.equals(other.packageName)
                    && ruleName.equals(other.ruleName)
                    && Arrays.equals(factHandleIds, other.factHandleIds);
        }

        @Override
        public int hashCode() {
            int result = packageName.hashCode();
            result = 31 * result + ruleName.hashCode();
            result = 31 * result + Arrays.hashCode(factHandleIds);
            return result;
        }
    }
}
