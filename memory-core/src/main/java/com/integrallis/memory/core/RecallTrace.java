/*
 * Copyright 2026 Integrallis Software, LLC
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.integrallis.memory.core;

import com.integrallis.memory.api.query.RecallManifest;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Collects, during one recall, why each candidate that was not served was left out (#519): the
 * excluded half of a {@link RecallManifest}. Handed to {@link MemoryStore#recall} through {@link
 * MemoryStore.RecallAccess#trace()}; each stage that drops a candidate records its rule here.
 *
 * <p>The first rule recorded for a record wins, since the stage that dropped it first is the one
 * that decided. A record recorded as unreadable is only counted, never named, whatever was recorded
 * for it before or after, and a record later served is removed. Not thread-safe: one recall, one
 * trace.
 */
public final class RecallTrace {

  private final LinkedHashMap<String, RecallManifest.Excluded> excluded = new LinkedHashMap<>();
  private final Set<String> unreadable = new LinkedHashSet<>();
  private final Set<String> served = new LinkedHashSet<>();

  /** Records that {@code id} was left out by {@code rule}, unless a stage recorded it first. */
  public void exclude(String id, RecallManifest.Rule rule, String reason) {
    if (served.contains(id) || unreadable.contains(id)) {
      return;
    }
    excluded.putIfAbsent(id, new RecallManifest.Excluded(id, rule, reason));
  }

  /** Records a candidate the caller may not read: counted, never named. */
  public void unreadable(String id) {
    excluded.remove(id);
    if (!served.contains(id)) {
      unreadable.add(id);
    }
  }

  /** Records that {@code id} reached the caller, so no rule excludes it. */
  public void served(String id) {
    served.add(id);
    excluded.remove(id);
    unreadable.remove(id);
  }

  /** Whether a rule or the unreadable count already accounts for {@code id}. */
  public boolean accounted(String id) {
    return excluded.containsKey(id) || unreadable.contains(id) || served.contains(id);
  }

  /** The readable candidates left out, in the order they were recorded. */
  public List<RecallManifest.Excluded> excluded() {
    return List.copyOf(excluded.values());
  }

  /** How many distinct candidates the caller may not read. */
  public int unreadable() {
    return unreadable.size();
  }
}
