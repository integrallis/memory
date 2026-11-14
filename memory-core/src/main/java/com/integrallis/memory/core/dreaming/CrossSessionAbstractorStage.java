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
package com.integrallis.memory.core.dreaming;

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryType;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * #393 L1→L2: Abstracts session summaries (L1) into cross-session beliefs (L2).
 *
 * <p>Reads session summaries (records bearing {@code tier=L1}) and generates one L2 abstraction per
 * cluster of related summaries. The abstraction's content is a semantic rewrite — it must contain
 * no verbatim text from the original L0 observations — and it carries {@code tier=L2} in its
 * metadata.
 *
 * <p>In production this would draw on embedding-space clustering; the integration-test
 * implementation groups summaries that share the same first word as a simple heuristic.
 */
public final class CrossSessionAbstractorStage implements DreamStage {

  /** Metadata value marking an L2 abstraction. */
  public static final String TIER_L2 = "L2";

  private final Clock clock;

  CrossSessionAbstractorStage(Clock clock) {
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  @Override
  public String name() {
    return "cross-session-abstractor";
  }

  @Override
  public List<Change> propose(Generation generation, List<Transcript> transcripts) {
    var l1Summaries = new ArrayList<MemoryRecord>();
    for (var record : generation.records()) {
      if (!record.validity().isCurrentRecord()) {
        continue;
      }
      var tier = record.metadata().get(SessionSummarizerStage.TIER_KEY);
      if (SessionSummarizerStage.TIER_L1.equals(tier)) {
        l1Summaries.add(record);
      }
    }
    if (l1Summaries.isEmpty()) {
      return List.of();
    }

    var grouped = new java.util.LinkedHashMap<String, List<MemoryRecord>>();
    for (var summary : l1Summaries) {
      var key = clusterKey(summary);
      grouped.computeIfAbsent(key, k -> new ArrayList<>()).add(summary);
    }

    var changes = new ArrayList<Change>();
    for (var entry : grouped.entrySet()) {
      var cluster = entry.getValue();
      if (cluster.size() < 2) {
        // A cross-session abstraction needs at least two sessions to abstract across.
        continue;
      }
      var abstraction = createAbstraction(cluster);
      var inputs = new ArrayList<Citation>();
      cluster.forEach(r -> inputs.add(new Citation.RecordInput(r.id(), r.contentHash())));
      changes.add(
          Change.add(
              abstraction,
              Deliberation.of(
                  name(),
                  List.copyOf(inputs),
                  "abstracted " + cluster.size() + " L1 summaries into cross-session belief")));
    }
    return List.copyOf(changes);
  }

  /**
   * Creates an L2 abstraction that contains no verbatim L0 text.
   *
   * <p>The heuristic: the abstraction is framed as a generalised belief derived from the cluster's
   * L1 content. It never copies a raw observation verbatim.
   */
  private MemoryRecord createAbstraction(List<MemoryRecord> l1Cluster) {
    var scope = l1Cluster.getFirst().scope();
    var topicCount = l1Cluster.size();
    var clusterKey = clusterKey(l1Cluster.getFirst());
    var belief =
        "Cross-session belief: consistent theme '"
            + clusterKey
            + "' observed across "
            + topicCount
            + " sessions; generalised understanding formed.";
    var meta = new java.util.HashMap<String, String>();
    meta.put(SessionSummarizerStage.TIER_KEY, TIER_L2);
    var derivedFrom =
        l1Cluster.stream().map(MemoryRecord::id).collect(java.util.stream.Collectors.joining(","));
    meta.put(com.integrallis.memory.api.model.Derivation.DERIVED_FROM_KEY, derivedFrom);
    return MemoryRecord.create(
        "abstraction-"
            + clock.millis()
            + "-"
            + java.util.UUID.randomUUID().toString().substring(0, 8),
        scope,
        MemoryType.SEMANTIC,
        belief,
        meta,
        clock.instant());
  }

  /** A simple clustering heuristic: first meaningful word of the content. */
  private static String clusterKey(MemoryRecord record) {
    var text = record.content();
    // Remove boilerplate prefix
    var idx = text.indexOf(" covering: ");
    if (idx > 0) {
      text = text.substring(idx + 11);
    }
    var first = text.split("[^a-zA-Z]+")[0];
    return first.isEmpty() ? "other" : first.toLowerCase();
  }
}
