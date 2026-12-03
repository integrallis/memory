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
   *
   * <p>Only records with the same scope (tenant, user, agent and session) and the same {@link
   * com.integrallis.memory.api.security.AccessPolicy} are compared, so no record is ever closed in
   * favour of one its owner may not read: one agent's memory is never merged into another's.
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
      var groups = new java.util.LinkedHashMap<List<Object>, List<MemoryRecord>>();
      for (var record : valid) {
        groups
            .computeIfAbsent(
                List.of(record.typeId(), record.content(), record.scope(), record.access()),
                k -> new ArrayList<>())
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
   * acceptance would refuse the whole proposal for closing it twice. A turn retracts only what was
   * recorded before it ({@code recordedAt} strictly before the turn's {@code createdAt}): a fact
   * the user states again after retracting it is a new statement the old turn does not speak of.
   */
  public DreamStage staleInvalidation() {
    return new StaleInvalidationStage();
  }

  /** The markers by which a turn retracts the text right after them. */
  private static final Set<String> STALE_MARKERS =
      Set.of("no", "not", "wrong", "incorrect", "correction");

  /**
   * Whether {@code turn} retracts {@code text}: it contains the text right after a stale marker
   * ({@code no}, {@code not}, {@code wrong}, {@code incorrect}, {@code correction},
   * case-insensitive, optionally followed by a colon or comma). Stale invalidation acts on it;
   * pattern notes do not count it as a recurrence.
   */
  static boolean retracts(String turn, String text) {
    var at = turn.indexOf(text);
    if (at < 0) {
      return false;
    }
    var lower = turn.substring(0, at).trim().toLowerCase();
    for (var marker : STALE_MARKERS) {
      if (lower.endsWith(marker) || lower.endsWith(marker + ":") || lower.endsWith(marker + ",")) {
        return true;
      }
    }
    return false;
  }

  private final class StaleInvalidationStage implements DreamStage {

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
          var said = messages.get(i).createdAt();
          for (var record : records) {
            if (!open(record) || !record.validity().recordedAt().isBefore(said)) {
              continue;
            }
            var text = record.content();
            if (content.contains(text)) {
              if (retracts(content, text)) {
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
   * never noted, and neither is one whose validity is closed. A turn that retracts the text (as
   * stale invalidation reads it) does not count as a recurrence.
   *
   * <p>The id is a SHA-256 over the source's id and the sorted session ids. A source has at most
   * one open note: when the sessions it recurs in grow past the note's, the stage proposes
   * superseding that note with one naming them all; when they do not (the same sessions, or some
   * ended), the note stands. The note carries only {@code derivedFrom} and {@link #PATTERN_OF_KEY},
   * never the source's claim keys, so admitting it cannot close its source, and it takes the
   * source's access policy.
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
      // The open note on each source, by the source's id.
      var notes = new java.util.HashMap<String, MemoryRecord>();
      generation.records().stream()
          .filter(DreamStages::open)
          .filter(r -> r.metadata().containsKey(PATTERN_OF_KEY))
          .forEach(r -> notes.putIfAbsent(r.metadata().get(PATTERN_OF_KEY), r));
      var valid =
          generation.records().stream()
              .filter(DreamStages::open)
              .filter(r -> !r.metadata().containsKey(PATTERN_OF_KEY))
              .toList();
      for (var record : valid) {
        var text = record.content();
        var sessions = new java.util.TreeMap<String, Citation>();
        for (var transcript : transcripts) {
          // A turn retracting the text speaks against it, not of it again.
          if (transcript.messages().stream()
              .anyMatch(m -> m.content().contains(text) && !retracts(m.content(), text))) {
            // cite the whole transcript as a coarse span
            sessions.put(
                transcript.sessionId(),
                new Citation.TranscriptSpan(
                    transcript.sessionId(), 0, transcript.messages().size()));
          }
        }
        if (sessions.size() < 2) {
          continue;
        }
        var sessionIds = List.copyOf(sessions.keySet());
        var noteId = noteId(record.id(), sessionIds);
        if (held.contains(noteId)) {
          continue;
        }
        var previous = notes.get(record.id());
        if (previous != null && !strictlyWider(sessionIds, previous)) {
          // Already noted over these sessions, or over sessions this run does not all see: the
          // note stands, and a session ending does not churn it.
          continue;
        }
        var derivedFrom = String.join(",", sessionIds);
        // Only what the note is: derived from the sessions, noting this source. Nothing of the
        // source's claim (subject, predicate, object), trust, pins or verifications, so admission
        // never reads the note as a competing claim about the source's subject.
        var meta = new java.util.HashMap<String, String>();
        meta.put(Derivation.DERIVED_FROM_KEY, derivedFrom);
        meta.put(PATTERN_OF_KEY, record.id());
        List<Citation> inputs = new ArrayList<Citation>(sessions.values());
        inputs.add(new Citation.RecordInput(record.id(), record.contentHash()));
        var note =
            MemoryRecord.create(
                    noteId,
                    record.scope(),
                    MemoryType.SEMANTIC,
                    "Recurs across "
                        + sessionIds.size()
                        + " sessions ("
                        + derivedFrom
                        + "): "
                        + text,
                    meta,
                    clock.instant())
                // Whoever may not read the source may not read what it says, restated.
                .withAccess(record.access());
        var why =
            Deliberation.of(
                name(),
                List.copyOf(inputs),
                "occurs in " + sessionIds.size() + " sessions: " + derivedFrom);
        if (previous == null) {
          changes.add(Change.add(note, why));
        } else {
          var cited = new ArrayList<Citation>(inputs);
          cited.add(new Citation.RecordInput(previous.id(), previous.contentHash()));
          changes.add(
              Change.supersede(
                  previous.id(),
                  note,
                  Deliberation.of(
                      name(),
                      List.copyOf(cited),
                      "occurs in "
                          + sessionIds.size()
                          + " sessions: "
                          + derivedFrom
                          + ", more than the note it replaces")));
        }
      }
      return List.copyOf(changes);
    }

    /** Whether {@code sessionIds} holds every session {@code note} was derived from, and more. */
    private static boolean strictlyWider(List<String> sessionIds, MemoryRecord note) {
      var before =
          java.util.Arrays.asList(
              note.metadata().getOrDefault(Derivation.DERIVED_FROM_KEY, "").split(","));
      return sessionIds.size() > before.size() && sessionIds.containsAll(before);
    }
  }

  /**
   * A pattern note's id: SHA-256 over the source's id and the sorted session ids, so the same
   * source over the same sessions always names the same note and different inputs do not collide.
   */
  static String noteId(String sourceId, List<String> sortedSessionIds) {
    try {
      var digest = java.security.MessageDigest.getInstance("SHA-256");
      digest.update(sourceId.getBytes(java.nio.charset.StandardCharsets.UTF_8));
      for (var session : sortedSessionIds) {
        digest.update((byte) 0x1F);
        digest.update(session.getBytes(java.nio.charset.StandardCharsets.UTF_8));
      }
      return "pattern-" + java.util.HexFormat.of().formatHex(digest.digest()).substring(0, 32);
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  /** Current and still valid: the only records a stage may act on or cite as live. */
  private static boolean open(MemoryRecord record) {
    return record.validity().isCurrentRecord() && record.validity().isOpenValidity();
  }
}
