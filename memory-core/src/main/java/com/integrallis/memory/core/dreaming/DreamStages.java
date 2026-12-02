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

  /**
   * The four stages' names, in the order a job built by {@link #dream} runs them. These are the
   * names the stages record in their deliberations and the switches surfaces expose.
   */
  public static final List<String> NAMES =
      List.of("duplicate-merge", "stale-invalidation", "verification-backfill", "pattern-notes");

  /** Clock passed at construction so every stage can timestamp its proposed records. */
  private final Clock clock;

  private DreamStages(Clock clock) {
    this.clock = Objects.requireNonNull(clock, "clock");
  }

  /** Creates a factory that produces stages timestamped from {@code clock}. */
  public static DreamStages of(Clock clock) {
    return new DreamStages(clock);
  }

  /**
   * The stage called {@code name}.
   *
   * @throws IllegalArgumentException when {@code name} is not one of {@link #NAMES}
   */
  public DreamStage stage(String name) {
    return switch (Objects.requireNonNull(name, "name")) {
      case "duplicate-merge" -> duplicateMerge();
      case "stale-invalidation" -> staleInvalidation();
      case "verification-backfill" -> verificationBackfill();
      case "pattern-notes" -> patternNotes();
      default ->
          throw new IllegalArgumentException(
              "no dreaming stage is named '" + name + "'; the stages are " + NAMES);
    };
  }

  /**
   * A job that runs the named stages, each once, in the order of {@link #NAMES} whatever order they
   * are given in, so two configurations that switch on the same stages run the same job.
   *
   * @throws IllegalArgumentException when no name is given or one is not a stage
   */
  public Dream dream(java.util.Collection<String> names) {
    var wanted = new java.util.LinkedHashSet<String>();
    for (var name : names) {
      stage(name); // refuses an unknown name before anything is built
      wanted.add(name);
    }
    if (wanted.isEmpty()) {
      throw new IllegalArgumentException("no dreaming stage named; the stages are " + NAMES);
    }
    return Dream.staged(clock, NAMES.stream().filter(wanted::contains).map(this::stage).toList());
  }

  /** Metadata key on a pattern note naming the memory it notes as recurring. */
  public static final String PATTERN_OF_KEY = "patternOf";

  // ------------------------------------------------------------------ 1. duplicate merge

  /**
   * Merges content-identical co-valid memories of one type, keeping the earliest and closing each
   * later one as superseded by it.
   *
   * <p>{@code Compaction.deduplicate}'s rule at exact text: the survivor of a group is the one with
   * the earliest {@link com.integrallis.memory.api.temporal.TemporalValidity#recordedAt()}, only
   * records of the same type are compared, and each later restatement is closed in favour of the
   * survivor ({@link Change#supersedeBy}) rather than replaced by a new copy of it, so after
   * acceptance exactly one current record holds the text and the next run finds nothing to merge.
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
              .filter(DreamStages::open)
              .sorted(Comparator.comparing((MemoryRecord r) -> r.validity().recordedAt()))
              .toList();
      var groups = new java.util.LinkedHashMap<List<String>, List<MemoryRecord>>();
      for (var record : valid) {
        groups
            .computeIfAbsent(List.of(record.typeId(), record.content()), k -> new ArrayList<>())
            .add(record);
      }
      var changes = new ArrayList<Change>();
      for (var group : groups.values()) {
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
          changes.add(
              Change.supersedeBy(
                  duplicate.id(),
                  survivor.id(),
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
   * marker must be followed by a colon, comma, or space, and then the exact memory text. A memory
   * whose validity is already closed is skipped: there is nothing left to invalidate, and
   * acceptance would refuse the whole proposal for closing it twice.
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
            if (!open(record)) {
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
   * <p>Confirmation markers are: "yes", "correct", "that's right", "true" — case-insensitive. A
   * memory whose validity is closed is skipped, and so is one that already carries a verification
   * from the same turn: the rationale names the session and turn, and acceptance records it in the
   * verification's note ({@code "proposal <id> (verification-backfill): <rationale>"}), so a turn
   * confirms a memory once however often the job runs over it.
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
            if (!open(record)) {
              continue;
            }
            var text = record.content();
            if (content.contains(text)) {
              var before = content.substring(0, content.indexOf(text)).trim();
              var rationale =
                  "turn "
                      + i
                      + " of session "
                      + transcript.sessionId()
                      + " confirms the exact text";
              if (isConfirmationMarker(before) && !alreadyVerified(record, rationale)) {
                var span = new Citation.TranscriptSpan(transcript.sessionId(), i, i + 1);
                var recordInput = new Citation.RecordInput(record.id(), record.contentHash());
                changes.add(
                    Change.verify(
                        record.id(),
                        Deliberation.of(name(), List.of(span, recordInput), rationale)));
              }
            }
          }
        }
      }
      return List.copyOf(changes);
    }

    private boolean alreadyVerified(MemoryRecord record, String rationale) {
      var cause = "(" + name() + "): " + rationale;
      return com.integrallis.memory.api.provenance.Verification.allOf(record.metadata()).stream()
          .anyMatch(v -> v.note().filter(note -> note.endsWith(cause)).isPresent());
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
   *
   * <p>The note says that the memory recurs ({@code "Recurs across 2 sessions (s1,s2): <text>"}),
   * so it never restates its source verbatim (a verbatim note would be a duplicate of it). Its id
   * is determined by the source and the sessions, and a note whose id the generation already holds
   * is not proposed again; a record that is itself a pattern note ({@link #PATTERN_OF_KEY}) is
   * never noted, and neither is one whose validity is closed.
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
      var held = new java.util.HashSet<String>();
      generation.records().forEach(r -> held.add(r.id()));
      var valid =
          generation.records().stream()
              .filter(DreamStages::open)
              .filter(r -> !r.metadata().containsKey(PATTERN_OF_KEY))
              .toList();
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
        var noteId = "pattern-" + record.id() + "-" + sessionIds.hashCode();
        if (sessionIds.size() >= 2 && !held.contains(noteId)) {
          var derivedFrom = String.join(",", sessionIds);
          var meta = new java.util.HashMap<>(record.metadata());
          meta.put(Derivation.DERIVED_FROM_KEY, derivedFrom);
          meta.put(PATTERN_OF_KEY, record.id());
          // The source's verifications are its own; the note has not been verified.
          meta.remove(com.integrallis.memory.api.provenance.Verification.VERIFIED_KEY);
          List<Citation> inputs = new ArrayList<Citation>(citations);
          inputs.add(new Citation.RecordInput(record.id(), record.contentHash()));
          var now = clock.instant();
          var note =
              MemoryRecord.create(
                  noteId,
                  record.scope(),
                  MemoryType.SEMANTIC,
                  "Recurs across " + sessionIds.size() + " sessions (" + derivedFrom + "): " + text,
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

  /** Current and still valid: the only records a stage may act on or cite as live. */
  private static boolean open(MemoryRecord record) {
    return record.validity().isCurrentRecord() && record.validity().isOpenValidity();
  }
}
