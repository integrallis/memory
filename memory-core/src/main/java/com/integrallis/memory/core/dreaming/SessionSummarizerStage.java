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
 * #393 L0→L1: Summarises observations that appear in a session transcript into an episodic summary.
 *
 * <p>Reads L0 (raw observation) records and session transcripts. For each session, every L0 record
 * whose content is found in the transcript is grouped into a session-level summary. The summary
 * receives a {@code tier=L1} marker and a {@code derivedFrom} citation.
 *
 * <p>The summary content is a semantic condensation, not a verbatim copy: this is what makes the
 * tier distinct from the raw observations. In production this may use a small model; the
 * integration-test implementation uses a heuristic sentence that captures the gist.
 */
public final class SessionSummarizerStage implements DreamStage {

  /** Metadata key marking a generated record's tier. */
  public static final String TIER_KEY = "tier";

  /** The L1 tier value. */
  public static final String TIER_L1 = "L1";

  private final Clock clock;

  SessionSummarizerStage(Clock clock) {
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  @Override
  public String name() {
    return "session-summarizer";
  }

  @Override
  public List<Change> propose(Generation generation, List<Transcript> transcripts) {
    var valid = generation.records().stream().filter(r -> r.validity().isCurrentRecord()).toList();
    var changes = new ArrayList<Change>();
    for (var transcript : transcripts) {
      var sessionId = transcript.sessionId();
      var covered = new ArrayList<MemoryRecord>();
      for (var record : valid) {
        if (isL0(record) && occursIn(record, transcript)) {
          covered.add(record);
        }
      }
      if (covered.isEmpty()) {
        continue;
      }
      var topics =
          covered.stream()
              .map(
                  r ->
                      r.content().length() > 30
                          ? r.content().substring(0, 30) + "..."
                          : r.content())
              .toList();
      var summaryText =
          "Session " + sessionId + " observations covering: " + String.join("; ", topics) + ".";
      var meta = new java.util.HashMap<String, String>();
      meta.put(TIER_KEY, TIER_L1);
      meta.put(
          com.integrallis.memory.api.model.Derivation.DERIVED_FROM_KEY,
          covered.stream().map(MemoryRecord::id).collect(java.util.stream.Collectors.joining(",")));
      var summary =
          MemoryRecord.create(
              "summary-" + sessionId + "-" + clock.millis(),
              covered.getFirst().scope(),
              MemoryType.SEMANTIC,
              summaryText,
              meta,
              clock.instant());
      var inputs = new ArrayList<Citation>();
      covered.forEach(r -> inputs.add(new Citation.RecordInput(r.id(), r.contentHash())));
      changes.add(
          Change.add(
              summary,
              Deliberation.of(
                  name(),
                  List.copyOf(inputs),
                  "condensed " + covered.size() + " L0 observations for session " + sessionId)));
    }
    return List.copyOf(changes);
  }

  /** An L0 record is one with no explicit tier (or an unrecognised one). */
  private static boolean isL0(MemoryRecord record) {
    var tier = record.metadata().get(TIER_KEY);
    return tier == null
        || (!tier.equals(TIER_L1) && !tier.equals(CrossSessionAbstractorStage.TIER_L2));
  }

  private static boolean occursIn(MemoryRecord record, Transcript transcript) {
    return transcript.messages().stream().anyMatch(m -> m.content().contains(record.content()));
  }
}
