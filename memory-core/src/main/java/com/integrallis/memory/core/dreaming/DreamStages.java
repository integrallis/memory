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

import com.integrallis.memory.api.model.Derivation;
import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryType;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * The four switchable dreaming stages of #28, each runnable alone, each naming itself in the
 * changes it produces.
 *
 * <p>These are heuristic-based implementations that do not require a model. A later version may
 * replace the text-matching rules with model-based extraction.
 */
public final class DreamStages {

  /** Clock passed at construction so every stage can timestamp its proposed records. */
  private final Clock clock;

  private DreamStages(Clock clock) {
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /** Creates a factory that produces stages timestamped from {@code clock}. */
  public static DreamStages of(Clock clock) {
    return new DreamStages(clock);
  }

  // ------------------------------------------------------------------ 1. duplicate merge

  /**
   * Merges content-identical co-valid memories, keeping the earliest and superseding the rest.
   *
   * <p>Two memories are duplicates when their {@link MemoryRecord#content()} is identical. The
   * survivor is the one with the earliest {@link MemoryRecord#validity()} {@link
   * com.integrallis.memory.api.temporal.TemporalValidity#recordedAt()}.
   */
  public DreamStage duplicateMerge() {
    return new DuplicateMergeStage();
  }

  private final class DuplicateMergeStage implements DreamStage {
    @Override
    public String name() {
      return "duplicate-merge";
    }

    @Override
    public List<Change> propose(Generation generation, List<Transcript> transcripts) {
      var valid =
          generation.records().stream()
              .filter(r -> r.validity().isCurrentRecord())
              .sorted(Comparator.comparing((MemoryRecord r) -> r.validity().recordedAt()))
              .toList();
      var byContent = new java.util.LinkedHashMap<String, List<MemoryRecord>>();
      for (var record : valid) {
        byContent.computeIfAbsent(record.content(), k -> new ArrayList<>()).add(record);
      }
      var changes = new ArrayList<Change>();
      for (var group : byContent.values()) {
        if (group.size() < 2) {
          continue;
        }
        var survivor = group.getFirst();
        for (int i = 1; i < group.size(); i++) {
          var duplicate = group.get(i);
          List<Citation> inputs =
              List.of(
                  new Citation.RecordInput(survivor.id(), survivor.contentHash()),
                  new Citation.RecordInput(duplicate.id(), duplicate.contentHash()));
          var replacement = newSurvivor(survivor, inputs, name());
          changes.add(
              Change.supersede(
                  duplicate.id(),
                  replacement,
                  Deliberation.of(
                      name(),
                      inputs,
                      "duplicate of " + survivor.id() + ", content matches, survivor earlier")));
        }
      }
      return List.copyOf(changes);
    }
  }

  // ------------------------------------------------------------------ 2. stale invalidation

  /**
   * Invalidates a memory when a transcript turn contains its exact text prefixed by a stale marker.
   *
   * <p>Stale markers are: "no", "not", "wrong", "incorrect", "correction" — case-insensitive. The
   * marker must be followed by a colon, comma, or space, and then the exact memory text.
   */
  public DreamStage staleInvalidation() {
    return new StaleInvalidationStage();
  }

  private final class StaleInvalidationStage implements DreamStage {
    private static final Set<String> MARKERS =
        Set.of("no", "not", "wrong", "incorrect", "correction");

    @Override
    public String name() {
      return "stale-invalidation";
    }

    @Override
    public List<Change> propose(Generation generation, List<Transcript> transcripts) {
      var changes = new ArrayList<Change>();
      var records = generation.records();
      for (var transcript : transcripts) {
        var messages = transcript.messages();
        for (int i = 0; i < messages.size(); i++) {
          var content = messages.get(i).content();
          for (var record : records) {
            if (!record.validity().isCurrentRecord()) {
              continue;
            }
            var text = record.content();
            if (content.contains(text)) {
              var before = content.substring(0, content.indexOf(text)).trim();
              if (isStaleMarker(before)) {
                var span = new Citation.TranscriptSpan(transcript.sessionId(), i, i + 1);
                var recordInput = new Citation.RecordInput(record.id(), record.contentHash());
                changes.add(
                    Change.invalidate(
                        record.id(),
                        Deliberation.of(
                            name(),
                            List.of(span, recordInput),
                            "transcript contains stale marker before exact text")));
              }
            }
          }
        }
      }
      return List.copyOf(changes);
    }

    private static boolean isStaleMarker(String before) {
      var lower = before.toLowerCase();
      for (var marker : MARKERS) {
        if (lower.endsWith(marker)
            || lower.endsWith(marker + ":")
            || lower.endsWith(marker + ",")) {
          return true;
        }
      }
      return false;
    }
  }

  // ------------------------------------------------------------------ 3. verification backfill

  /**
   * Verifies a memory when a transcript turn contains its exact text prefixed by a confirmation
   * marker.
   *
   * <p>Confirmation markers are: "yes", "correct", "that's right", "true" — case-insensitive.
   */
  public DreamStage verificationBackfill() {
    return new VerificationBackfillStage();
  }

  private final class VerificationBackfillStage implements DreamStage {
    private static final Set<String> MARKERS = Set.of("yes", "correct", "that's right", "true");

    @Override
    public String name() {
      return "verification-backfill";
    }

    @Override
    public List<Change> propose(Generation generation, List<Transcript> transcripts) {
      var changes = new ArrayList<Change>();
      var records = generation.records();
      for (var transcript : transcripts) {
        var messages = transcript.messages();
        for (int i = 0; i < messages.size(); i++) {
          var content = messages.get(i).content();
          for (var record : records) {
            if (!record.validity().isCurrentRecord()) {
              continue;
            }
            var text = record.content();
            if (content.contains(text)) {
              var before = content.substring(0, content.indexOf(text)).trim();
              if (isConfirmationMarker(before)) {
                var span = new Citation.TranscriptSpan(transcript.sessionId(), i, i + 1);
                var recordInput = new Citation.RecordInput(record.id(), record.contentHash());
                changes.add(
                    Change.verify(
                        record.id(),
                        Deliberation.of(
                            name(),
                            List.of(span, recordInput),
                            "transcript contains confirmation marker before exact text")));
              }
            }
          }
        }
      }
      return List.copyOf(changes);
    }

    private static boolean isConfirmationMarker(String before) {
      var lower = before.toLowerCase();
      for (var marker : MARKERS) {
        if (lower.endsWith(marker)
            || lower.endsWith(marker + ":")
            || lower.endsWith(marker + ",")) {
          return true;
        }
      }
      // "that's right" is a multi-word marker
      return lower.endsWith("that's right") || lower.endsWith("that's right,");
    }
  }

  // ------------------------------------------------------------------ 4. cross-session pattern
  // notes

  /**
   * Finds memories whose exact text appears in transcripts from two or more sessions, and proposes
   * adding a pattern note with {@code derivedFrom} to every source.
   */
  public DreamStage patternNotes() {
    return new PatternNoteStage();
  }

  private final class PatternNoteStage implements DreamStage {
    @Override
    public String name() {
      return "pattern-notes";
    }

    @Override
    public List<Change> propose(Generation generation, List<Transcript> transcripts) {
      var changes = new ArrayList<Change>();
      var valid =
          generation.records().stream().filter(r -> r.validity().isCurrentRecord()).toList();
      for (var record : valid) {
        var text = record.content();
        var sessionIds = new ArrayList<String>();
        var citations = new ArrayList<Citation>();
        for (var transcript : transcripts) {
          var found = transcript.messages().stream().anyMatch(m -> m.content().contains(text));
          if (found) {
            sessionIds.add(transcript.sessionId());
            // cite the whole transcript as a coarse span
            citations.add(
                new Citation.TranscriptSpan(
                    transcript.sessionId(), 0, transcript.messages().size()));
          }
        }
        if (sessionIds.size() >= 2) {
          var derivedFrom = String.join(",", sessionIds);
          var meta = new java.util.HashMap<>(record.metadata());
          meta.put(Derivation.DERIVED_FROM_KEY, derivedFrom);
          List<Citation> inputs = new ArrayList<Citation>(citations);
          inputs.add(new Citation.RecordInput(record.id(), record.contentHash()));
          var now = clock.instant();
          var note =
              MemoryRecord.create(
                  "pattern-" + record.id() + "-" + sessionIds.hashCode(),
                  record.scope(),
                  MemoryType.SEMANTIC,
                  text,
                  meta,
                  now);
          changes.add(
              Change.add(
                  note,
                  Deliberation.of(
                      name(),
                      List.copyOf(inputs),
                      "occurs in " + sessionIds.size() + " sessions: " + derivedFrom)));
        }
      }
      return List.copyOf(changes);
    }
  }

  // ------------------------------------------------------------------ 5. learned hierarchy (#393)

  /**
   * Summarises L0 observations into session-level L1 summaries (#393).
   *
   * <p>Not a replacement for the heuristic stages above; an additional tier that learns structure
   * from transcripts rather than matching exact text.
   */
  public DreamStage sessionSummarizer() {
    return new SessionSummarizerStage(clock);
  }

  /**
   * Abstracts L1 session summaries into cross-session L2 beliefs (#393).
   *
   * <p>Produces records with {@code tier=L2} whose content does not contain verbatim L0 text.
   */
  public DreamStage crossSessionAbstractor() {
    return new CrossSessionAbstractorStage(clock);
  }

  /**
   * Archives unaccessed L0 observations that have aged beyond the threshold (#393).
   *
   * @param ageThreshold memories older than this with zero access are candidates
   */
  public DreamStage archivalForgetting(Duration ageThreshold) {
    return new ArchivalForgettingStage(clock, ageThreshold);
  }

  // ------------------------------------------------------------------ helpers

  /**
   * A new memory that carries the survivor's content and metadata plus a SUPERSEDED_BY_KEY pointing
   * at the survivor, written under CONSOLIDATION authority.
   */
  private static MemoryRecord newSurvivor(
      MemoryRecord survivor, List<Citation> inputs, String stageName) {
    var meta = new java.util.HashMap<>(survivor.metadata());
    meta.put(
        "supersededBy", survivor.id()); // informal key; the Change itself carries the formal target
    return new MemoryRecord(
        survivor.id()
            + "-merged-"
            + stageName
            + "-"
            + java.util.UUID.randomUUID().toString().substring(0, 8),
        survivor.scope(),
        survivor.typeId(),
        survivor.content(),
        meta,
        survivor.validity(),
        survivor.lastAccessedAt(),
        survivor.accessCount(),
        survivor.importance(),
        survivor.access());
  }
}
