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

  /**
   * The namespace of metadata keys dreaming writes. A write that is not dreaming's (authority other
   * than CONSOLIDATION) may not set a key in it: {@code SecuredMemoryStore} refuses it.
   */
  public static final String RESERVED_PREFIX = "dreaming.";

  static {
    // One namespace, two names: the engine-provenance list must reserve dreaming's prefix.
    if (!com.integrallis.memory.api.provenance.EngineProvenance.RESERVED_PREFIXES.contains(
        RESERVED_PREFIX)) {
      throw new IllegalStateException(RESERVED_PREFIX + " is not engine provenance");
    }
  }

  /** Metadata key on a pattern note naming the memory it notes as recurring. */
  public static final String PATTERN_OF_KEY =
      com.integrallis.memory.api.model.Derivation.PATTERN_OF_KEY;

  static {
    // A citation the derived-source cascade reads (Derivation.CITATION_KEYS), in dreaming's
    // namespace so a caller's write cannot state it.
    if (!PATTERN_OF_KEY.startsWith(RESERVED_PREFIX)) {
      throw new IllegalStateException(PATTERN_OF_KEY + " is outside " + RESERVED_PREFIX);
    }
  }

  /**
   * Whether {@code record} is a pattern note dreaming wrote: it carries {@link #PATTERN_OF_KEY} and
   * the proposal stamp ({@link ProposedGeneration#PROPOSAL_KEY}) acceptance writes, under
   * CONSOLIDATION authority. All three are engine provenance a caller's write may not state, so
   * user metadata cannot pass for a note.
   */
  static boolean isNote(MemoryRecord record) {
    return record.metadata().containsKey(PATTERN_OF_KEY)
        && record.metadata().containsKey(ProposedGeneration.PROPOSAL_KEY)
        && com.integrallis.memory.api.provenance.WriteAuthority.of(record.metadata())
            .filter(a -> a == com.integrallis.memory.api.provenance.WriteAuthority.CONSOLIDATION)
            .isPresent();
  }

  /**
   * Whether a transcript's turns may act on {@code record}: the session's owner owns the record.
   * The owner is the session's agent, or the user for a session no agent owns; the record must be
   * that agent's (or, for the user, no agent's), and a record private to a named owner must name
   * this one. No stage acts on a record from a session whose owner could not read or write it.
   */
  static boolean owns(Transcript transcript, MemoryRecord record) {
    if (!transcript.agentId().equals(record.scope().agentId())) {
      return false;
    }
    var principal = transcript.agentId().orElse(record.scope().scopeId());
    var access = record.access();
    return switch (access.visibility()) {
      case PRIVATE -> access.ownerId().filter(principal::equals).isPresent();
      case SHARED -> false;
      case SEGMENT, TENANT -> true;
    };
  }

  /**
   * When {@code record} was stated: the earliest of the session turns it was promoted from, when
   * promotion stamped them ({@code wm.sourceTurns}, engine provenance a caller cannot state) and
   * they are still in that session's transcript, in the incarnation promotion stamped ({@code
   * wm.sourceSession}, #527), under the ids the session gave them; otherwise when it was recorded.
   * An extracted fact is recorded when extraction runs, which can be after the user took it back in
   * the same session; dated at its source turn, the retraction still reaches it. {@code
   * derivedFrom} is never read here: a caller may state it.
   */
  static java.time.Instant statedAt(MemoryRecord record, List<Transcript> transcripts) {
    var recorded = record.validity().recordedAt();
    var from =
        record.metadata().get(com.integrallis.memory.core.WorkingMemorySessions.SOURCE_TURNS);
    var session = record.scope().sessionId();
    if (from == null || from.isBlank() || session.isEmpty()) {
      return recorded;
    }
    var turns = Set.copyOf(java.util.Arrays.asList(from.split(",")));
    // The incarnation promotion stamped (#527): only that incarnation's turns are the fact's. A
    // fact promoted before incarnations were stamped names none and matches by session id alone.
    var incarnation =
        java.util.Optional.ofNullable(
            record
                .metadata()
                .get(com.integrallis.memory.core.WorkingMemorySessions.SOURCE_SESSION));
    java.time.Instant earliest = null;
    for (var transcript : transcripts) {
      if (!transcript.sessionId().equals(session.get())
          || (incarnation.isPresent() && !incarnation.equals(transcript.incarnation()))) {
        continue;
      }
      for (var message : transcript.messages()) {
        if (message.id() != null
            && turns.contains(message.id())
            && (earliest == null || message.createdAt().isBefore(earliest))) {
          earliest = message.createdAt();
        }
      }
    }
    return earliest != null && earliest.isBefore(recorded) ? earliest : recorded;
  }

  // ------------------------------------------------------------------ 1. duplicate merge

  /**
   * Merges content-identical co-valid memories of one type, keeping the highest-trust copy and
   * closing each other one as superseded by it.
   *
   * <p>The survivor of a group is elected by {@link
   * com.integrallis.memory.core.MemoryStore#duplicateSurvivor} (#498, #499 review): the copy of
   * highest {@link com.integrallis.memory.api.provenance.Trust}, then the earliest {@link
   * com.integrallis.memory.api.temporal.TemporalValidity#recordedAt()}, then the smallest id. Only
   * records of the same type are compared, and each other restatement is closed in favour of the
   * survivor ({@link Change#supersedeBy}) rather than replaced by a new copy of it, so after
   * acceptance one current record holds the text (beside any pinned copy) and the next run finds
   * nothing to merge. Keeping the earliest whatever its trust left a later copy of higher trust
   * unmerged on every run.
   *
   * <p>A restatement compaction would keep ({@link
   * com.integrallis.memory.core.MemoryStore#compactionKeeps}: pinned, or above the survivor's
   * trust) is not proposed.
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
        // The one election rule every merging path uses (#498, #499 review).
        var survivor = com.integrallis.memory.core.MemoryStore.duplicateSurvivor(group);
        var survivorTrust = com.integrallis.memory.api.provenance.Trust.of(survivor.metadata());
        for (var duplicate : group) {
          if (duplicate == survivor) {
            continue;
          }
          // Compaction's rule (#268, #489 re-review): a pinned restatement, or one above the
          // survivor's trust, is not merged, so it is not proposed run after run and refused.
          if (com.integrallis.memory.core.MemoryStore.compactionKeeps(duplicate, survivorTrust)
              != null) {
            continue;
          }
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
                      "duplicate of "
                          + survivor.id()
                          + ", content matches, "
                          + survivorReason(survivor, duplicate))));
        }
      }
      return List.copyOf(changes);
    }

    /** Why {@code survivor} was kept over {@code duplicate}, for the change's rationale. */
    private static String survivorReason(MemoryRecord survivor, MemoryRecord duplicate) {
      var survivorTrust = com.integrallis.memory.api.provenance.Trust.of(survivor.metadata());
      if (survivorTrust.compareTo(
              com.integrallis.memory.api.provenance.Trust.of(duplicate.metadata()))
          > 0) {
        return "survivor trusted higher (" + survivorTrust.declared() + ")";
      }
      return "survivor earlier";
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
   * the user states again after retracting it is a new statement the old turn does not speak of. A
   * fact extracted from a turn is dated at that turn ({@link #statedAt}). Only records the
   * session's owner owns are reached ({@link #owns}).
   */
  public DreamStage staleInvalidation() {
    return new StaleInvalidationStage();
  }

  /** The markers by which a turn retracts the text right after them. */
  private static final List<String> STALE_MARKERS =
      List.of("no", "not", "wrong", "incorrect", "correction");

  /** The markers by which a turn confirms the text right after them. */
  private static final List<String> CONFIRMATION_MARKERS =
      List.of("yes", "correct", "that's right", "true");

  /**
   * Whether {@code turn} retracts {@code text}: it contains the text right after a stale marker
   * ({@code no}, {@code not}, {@code wrong}, {@code incorrect}, {@code correction}) as whole words,
   * case-insensitive, optionally followed by a colon or comma. "In Reno, X" does not retract X.
   * Stale invalidation acts on it; pattern notes do not count it as a recurrence.
   */
  static boolean retracts(String turn, String text) {
    return markedBy(turn, text, STALE_MARKERS);
  }

  /**
   * Whether {@code turn} confirms {@code text}: as {@link #retracts}, with the confirmation markers
   * ({@code yes}, {@code correct}, {@code that's right}, {@code true}); "Incorrect, X" does not
   * confirm X.
   */
  static boolean confirms(String turn, String text) {
    return markedBy(turn, text, CONFIRMATION_MARKERS);
  }

  /** Whether the words right before {@code text}'s first occurrence are one of {@code markers}. */
  private static boolean markedBy(String turn, String text, List<String> markers) {
    var at = turn.indexOf(text);
    if (at < 0) {
      return false;
    }
    var words =
        java.util.Arrays.stream(turn.substring(0, at).toLowerCase().split("[^a-z']+"))
            .filter(w -> !w.isEmpty())
            .toList();
    var prefix = turn.substring(0, at).trim();
    if (!prefix.isEmpty() && !prefix.matches(".*[a-zA-Z'][:,]?$")) {
      return false; // the text follows something other than a word and an optional : or ,
    }
    for (var marker : markers) {
      var wanted = List.of(marker.split(" "));
      if (words.size() >= wanted.size()
          && words.subList(words.size() - wanted.size(), words.size()).equals(wanted)) {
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
            if (!open(record)
                || !owns(transcript, record)
                || !statedAt(record, transcripts).isBefore(said)) {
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
   * confirms a memory once however often the job runs over it. As with stale invalidation, a turn
   * reaches only records stated before it and owned by the session's owner.
   */
  public DreamStage verificationBackfill() {
    return new VerificationBackfillStage();
  }

  private final class VerificationBackfillStage implements DreamStage {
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
          var said = messages.get(i).createdAt();
          for (var record : records) {
            if (!open(record)
                || !owns(transcript, record)
                || !statedAt(record, transcripts).isBefore(said)) {
              continue;
            }
            var text = record.content();
            if (content.contains(text)) {
              var rationale =
                  "turn "
                      + i
                      + " of session "
                      + transcript.sessionId()
                      + " confirms the exact text";
              if (confirms(content, text) && !alreadyVerified(record, rationale)) {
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
  }

  // ------------------------------------------------------------------ 4. cross-session pattern
  // notes

  /**
   * Finds memories whose exact text appears in transcripts from two or more sessions, and proposes
   * adding a pattern note with {@code derivedFrom} to every source.
   *
   * <p>The note says that the memory recurs and names it ({@code "Recurs across 2 sessions (s1,s2)
   * from <id>: <text>"}): it never restates its source verbatim, and two notes about different
   * records are never duplicates of each other. Only sessions the record's owner owns count ({@link
   * #owns}). A note whose id the generation already holds is not proposed again; a pattern note
   * (recognised by provenance, {@link #isNote}, not by user metadata) is never noted, and neither
   * is a record whose validity is closed or whose content is blank. Empty text matches every
   * transcript but is not a recurring statement. A turn that retracts the text (as stale
   * invalidation reads it) does not count as a recurrence.
   *
   * <p>The id is a SHA-256 over the source's id and the sorted session ids. A source has at most
   * one open note: when the sessions it recurs in grow past the note's, the stage proposes
   * superseding that note with one naming them all; when they do not (the same sessions, or some
   * ended), the note stands. The note carries only {@code derivedFrom}, {@link #PATTERN_OF_KEY}
   * and, for a source held below REPORTED, the source's trust (#651 review), never the source's
   * claim keys, so admitting it cannot close its source, and it takes the source's access policy.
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
          .filter(DreamStages::isNote)
          .forEach(r -> notes.putIfAbsent(r.metadata().get(PATTERN_OF_KEY), r));
      var valid =
          generation.records().stream()
              .filter(DreamStages::open)
              .filter(r -> !isNote(r) && !r.content().isBlank())
              .toList();
      for (var record : valid) {
        var text = record.content();
        var sessions = new java.util.TreeMap<String, Citation>();
        for (var transcript : transcripts) {
          // A turn retracting the text speaks against it, not of it again.
          // Only the record owner's sessions count: another owner's turns never act on it.
          if (owns(transcript, record)
              && transcript.messages().stream()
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
        // source's claim (subject, predicate, object), pins or verifications, so admission never
        // reads the note as a competing claim about the source's subject; of its trust, only a
        // level below REPORTED, so the note is never believed more than its source.
        var meta = new java.util.HashMap<String, String>();
        meta.put(Derivation.DERIVED_FROM_KEY, derivedFrom);
        meta.put(PATTERN_OF_KEY, record.id());
        // Not above its source (#651 review): the note restates the source's text, so it is
        // believed no more than the source is, as a consolidation summary or a claim trunk is.
        // Absent reads as REPORTED, which no source below it can raise.
        var sourceTrust = com.integrallis.memory.api.provenance.Trust.of(record.metadata());
        if (sourceTrust.compareTo(com.integrallis.memory.api.provenance.Trust.REPORTED) < 0) {
          meta.put(com.integrallis.memory.api.provenance.Trust.TRUST_KEY, sourceTrust.declared());
        }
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
                        + ") from "
                        + record.id()
                        + ": "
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
