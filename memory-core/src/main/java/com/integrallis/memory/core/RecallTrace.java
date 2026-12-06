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
import com.integrallis.memory.api.query.ScoredId;
import com.integrallis.memory.core.retrieval.TimeWindowParser;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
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
 *
 * <p>It also records what each signal contributed (#71's {@code explain}): every channel's ranking
 * as it entered fusion and the fused order, read afterwards per result with {@link #explain}.
 * Channels: {@code semantic}, {@code lexical}, {@code source-semantic} and {@code source-lexical}
 * (#266), {@code temporalWindow} (#68) and {@code entity} (#71), each present only when it ran and
 * returned something. Rankings are recorded after records the caller may not read were removed, so
 * a rank never counts a record the caller was not served. {@code fusion} is the record's place in
 * the fused order and its fused score; with one channel there is no fusion and it repeats that
 * channel. A reranker, trust quota or claim walk after fusion is not described: the result order
 * says what they did.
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

  /** A record's place in one ranking: 1-based rank and that ranking's score for it. */
  public record Signal(int rank, double score) {}

  private final Map<String, List<ScoredId>> channels = new LinkedHashMap<>();
  private List<ScoredId> fused = List.of();
  private TimeWindowParser.Window window;

  /** Records the rankings that entered fusion, by channel name, in fusion order. */
  public void rankings(List<String> names, List<List<ScoredId>> rankings) {
    if (names.size() != rankings.size()) {
      throw new IllegalArgumentException(
          names.size() + " channel names for " + rankings.size() + " rankings");
    }
    channels.clear();
    for (var i = 0; i < names.size(); i++) {
      channels.put(names.get(i), List.copyOf(rankings.get(i)));
    }
  }

  /** Records the fused order. */
  public void fused(List<ScoredId> order) {
    fused = List.copyOf(Objects.requireNonNull(order, "order"));
  }

  /** Records the question's time window, when the temporal channel read one. */
  public void window(TimeWindowParser.Window read) {
    window = read;
  }

  /** The question's time window, when the temporal channel read one. */
  public Optional<TimeWindowParser.Window> window() {
    return Optional.ofNullable(window);
  }

  /**
   * Each signal's contribution to record {@code id}: every channel that ranked it, then {@code
   * fusion}. Empty for a record no ranking held (a claim walk's narration).
   */
  public Map<String, Signal> explain(String id) {
    Objects.requireNonNull(id, "id");
    var signals = new LinkedHashMap<String, Signal>();
    channels.forEach((name, ranking) -> place(ranking, id).ifPresent(s -> signals.put(name, s)));
    place(fused, id).ifPresent(s -> signals.put("fusion", s));
    return signals;
  }

  /**
   * Record {@code id}'s {@code explain} as every surface reports it (REST, the CLI, MCP): {@code
   * signals}, each channel that ranked it then {@code fusion}, as {@code {rank, score}}; and {@code
   * window}, the question's time window as {@code start/end}, when the temporal channel read one.
   */
  public Map<String, Object> explanation(String id) {
    var signals = new LinkedHashMap<String, Object>();
    explain(id)
        .forEach(
            (name, signal) -> {
              var place = new LinkedHashMap<String, Object>();
              place.put("rank", signal.rank());
              place.put("score", signal.score());
              signals.put(name, place);
            });
    var explained = new LinkedHashMap<String, Object>();
    explained.put("signals", signals);
    window().ifPresent(read -> explained.put("window", read.toString()));
    return explained;
  }

  private static Optional<Signal> place(List<ScoredId> ranking, String id) {
    for (var i = 0; i < ranking.size(); i++) {
      if (ranking.get(i).id().equals(id)) {
        return Optional.of(new Signal(i + 1, ranking.get(i).score()));
      }
    }
    return Optional.empty();
  }
}
