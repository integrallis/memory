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

import com.integrallis.memory.api.model.MemoryRecord;
import com.integrallis.memory.api.model.MemoryScope;
import com.integrallis.memory.api.temporal.InvalidationClaim;
import com.integrallis.memory.api.temporal.InvalidationReason;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Predicate;

/**
 * What reverting one task's direct writes would do (#293), computed without writing anything: the
 * dry run that {@link MemoryStore#applyTaskRevert} is bound to by its {@link #fingerprint()}.
 *
 * <p>A task is named by its <b>writer</b> and its window. The writer is a scope's agent (no agent:
 * the user writing directly) and, when the scope names one, its session; a record is the task's
 * when its own scope has that agent (and session) and it was recorded at or after {@code since}
 * and, when {@code until} is given, before it. Never the task's: a record a revert wrote or retired
 * (it carries {@link #TASK_REVERT_KEY}, which makes a second revert a no-op), and a version the
 * engine authored (the system write authority, a dreamed proposal's write, a predicate re-key).
 * Records the caller may not read and write are not seen at all: they are neither listed nor
 * touched.
 *
 * <ul>
 *   <li>{@link #retire()}: the task's records still current and not pinned, oldest first.
 *   <li>{@link #reinstate()}: each earlier belief a task write superseded or merged away (it names
 *       the write under {@link MemoryStore#SUPERSEDED_BY_KEY}, #535) or bounded as history (a late
 *       write valid from before the task's write, closed where it begins, #491), when every record
 *       that superseded it since is the task's (or the task deleted its own write), and nothing
 *       else closed it since. Written again as a new version; the original is closed at its own
 *       valid-from, so as known now exactly one of the two holds, and as known before the revert
 *       nothing changed.
 *   <li>{@link #review()}: what the revert does not decide alone, each with a review item: an
 *       earlier belief something other than the task superseded or closed since ({@link
 *       Held.Kind#SUPERSEDED_SINCE}, {@link Held.Kind#CLOSED_SINCE}), and a task write that is
 *       pinned ({@link Held.Kind#PINNED}: a pin holds, as for compaction, #268).
 *   <li>{@link #left()}: earlier beliefs the revert leaves as they are, reported only: one
 *       retracted or expired since by something other than the task ({@link
 *       Held.Kind#RETRACTED_SINCE}), or one whose replacing task write is pinned.
 * </ul>
 *
 * @param writer the task's writer: segment, agent, and optionally session
 * @param since inclusive lower bound on the task's records' recordedAt
 * @param until exclusive upper bound, when given
 * @param retire the ids to retire
 * @param reinstate the beliefs to restore
 * @param review what goes to review
 * @param left what is reported and left alone
 * @param fingerprint what the plan read: an apply against a segment that has moved is refused
 */
public record TaskRevertPlan(
    MemoryScope writer,
    Instant since,
    Optional<Instant> until,
    List<String> retire,
    List<Reinstatement> reinstate,
    List<Held> review,
    List<Held> left,
    String fingerprint) {

  /**
   * Metadata stamped on every record a revert retires or writes, with the revert's id: neither is a
   * task write a later revert could select.
   */
  public static final String TASK_REVERT_KEY =
      com.integrallis.memory.api.provenance.EngineProvenance.TASK_REVERT;

  /** Metadata on a version a revert wrote: the id of the earlier belief it restores. */
  public static final String REINSTATES_KEY =
      com.integrallis.memory.api.provenance.EngineProvenance.REINSTATES;

  /**
   * An earlier belief to restore.
   *
   * @param incumbentId the record a task write superseded
   * @param supersededBy the task write that superseded it
   */
  public record Reinstatement(String incumbentId, String supersededBy) {}

  /**
   * A record the revert does not settle by itself.
   *
   * @param kind why
   * @param recordId the earlier belief, or for {@link Kind#PINNED} the pinned task write
   * @param taskWriteId the task write involved
   * @param currentId what is current in its place now, written by someone other than the task;
   *     empty when nothing is
   * @param reason the same, for a person
   * @param named every record id {@code reason} names (#686), which the journal line and the review
   *     item quoting it carry, so a reader who may not read one is not shown the reason
   */
  public record Held(
      Kind kind,
      String recordId,
      String taskWriteId,
      Optional<String> currentId,
      String reason,
      List<String> named) {

    public Held {
      named = List.copyOf(named);
    }

    /** A held record whose reason names only its own ids. */
    public Held(
        Kind kind, String recordId, String taskWriteId, Optional<String> currentId, String reason) {
      this(kind, recordId, taskWriteId, currentId, reason, idsOf(recordId, taskWriteId, currentId));
    }

    private static List<String> idsOf(
        String recordId, String taskWriteId, Optional<String> currentId) {
      var ids = new java.util.LinkedHashSet<String>();
      ids.add(recordId);
      ids.add(taskWriteId);
      currentId.ifPresent(ids::add);
      return List.copyOf(ids);
    }

    /** Why a record is held or left. */
    public enum Kind {
      /** Something other than the task superseded the task's write since; a CONFLICT item. */
      SUPERSEDED_SINCE,
      /** The task's write was closed since by something other than the task; an INFERRED item. */
      CLOSED_SINCE,
      /** A task write that is pinned: not retired, an INFERRED item on it. */
      PINNED,
      /** The earlier belief itself was retracted or expired since: left alone. */
      RETRACTED_SINCE
    }
  }

  /**
   * What an apply did.
   *
   * @param revertId the id every journal line and marker of this revert carries
   * @param retired the task's records retired
   * @param reinstated each restored belief: the original's id and its new version's
   * @param reviewItems the review items queued
   */
  public record Outcome(
      String revertId, List<String> retired, List<Restored> reinstated, List<String> reviewItems) {

    public Outcome {
      retired = List.copyOf(retired);
      reinstated = List.copyOf(reinstated);
      reviewItems = List.copyOf(reviewItems);
    }
  }

  /** One restored belief: the original's id and the id of the version the revert wrote. */
  public record Restored(String incumbentId, String restoredId) {}

  /** The segment moved since the dry run; nothing was retired. */
  public static final class StaleException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    StaleException(String expected, String current) {
      super(
          "the segment moved since the task revert dry run (fingerprint "
              + expected
              + ", now "
              + current
              + "); nothing was reverted: preview again");
    }
  }

  /** The policy or the authority gate refuses this revert; nothing was reverted. */
  public static final class RefusedException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    RefusedException(String reason) {
      super(reason);
    }
  }

  public TaskRevertPlan {
    Objects.requireNonNull(writer, "writer");
    Objects.requireNonNull(since, "since");
    Objects.requireNonNull(until, "until");
    retire = List.copyOf(retire);
    reinstate = List.copyOf(reinstate);
    review = List.copyOf(review);
    left = List.copyOf(left);
    Objects.requireNonNull(fingerprint, "fingerprint");
  }

  /** Whether applying would change nothing. */
  public boolean isEmpty() {
    return retire.isEmpty() && reinstate.isEmpty() && review.isEmpty();
  }

  /** The id an apply of this plan journals and stamps. */
  String revertId() {
    return revertIdOf(fingerprint);
  }

  static String revertIdOf(String fingerprint) {
    return "task-revert-" + fingerprint.substring(0, Math.min(16, fingerprint.length()));
  }

  /**
   * The plan for a person: what would be retired, restored, held and left, and that nothing
   * changed.
   */
  public String render() {
    var out = new StringBuilder();
    out.append("Task revert (dry run) of writer ")
        .append(describe(writer))
        .append(" since ")
        .append(since)
        .append(until.map(u -> " until " + u).orElse(""))
        .append(": ");
    if (isEmpty() && left.isEmpty()) {
      return out.append("nothing to revert.").toString();
    }
    out.append(retire.size())
        .append(" to retire, ")
        .append(reinstate.size())
        .append(" to reinstate, ")
        .append(review.size())
        .append(" for review, ")
        .append(left.size())
        .append(" left as they are.");
    for (var id : retire) {
      out.append("\n  retire ").append(id);
    }
    for (var r : reinstate) {
      out.append("\n  reinstate ")
          .append(r.incumbentId())
          .append(" (superseded by ")
          .append(r.supersededBy())
          .append(')');
    }
    for (var h : review) {
      out.append("\n  review ").append(h.recordId()).append(": ").append(h.reason());
    }
    for (var h : left) {
      out.append("\n  leave ").append(h.recordId()).append(": ").append(h.reason());
    }
    return out.toString();
  }

  private static String describe(MemoryScope writer) {
    return writer.segmentKey()
        + "/"
        + writer.agentId().orElse("(user)")
        + writer.sessionId().map(s -> "/" + s).orElse("");
  }

  /** The name a writer's own claims carry: its agent, else the user. */
  static String writerName(MemoryScope writer) {
    return writer.agentId().orElse(writer.scopeId());
  }

  /** Whether {@code record} was written by {@code writer}: same agent, and session when named. */
  static boolean writtenBy(MemoryRecord record, MemoryScope writer) {
    return record.scope().agentId().equals(writer.agentId())
        && (writer.sessionId().isEmpty() || record.scope().sessionId().equals(writer.sessionId()));
  }

  /**
   * Whether the engine authored this version: the system write authority, a dreamed proposal's
   * write, or a predicate consolidation's re-key. Such a version is never a task write. An episode
   * an un-fold reinstated is judged by the folded version it reinstates instead ({@link #authorOf},
   * #554).
   */
  static boolean engineAuthored(MemoryRecord record) {
    var metadata = record.metadata();
    try {
      if (com.integrallis.memory.api.provenance.WriteAuthority.of(metadata)
          .map(com.integrallis.memory.api.provenance.EngineProvenance::isSystemAuthority)
          .orElse(false)) {
        return true;
      }
    } catch (IllegalArgumentException malformed) {
      return false;
    }
    return metadata.containsKey(
            com.integrallis.memory.core.dreaming.ProposedGeneration.PROPOSAL_KEY)
        || metadata.keySet().stream().anyMatch(k -> k.startsWith("dreaming."))
        || metadata.containsKey(
            com.integrallis.memory.core.consolidation.PredicateConsolidation.REKEYED_FROM_KEY)
        || metadata.containsKey(
            com.integrallis.memory.core.consolidation.PredicateConsolidation.CONSOLIDATION_KEY);
  }

  static boolean isCurrent(MemoryRecord record) {
    return record.validity().isOpenValidity() && record.validity().isCurrentRecord();
  }

  /**
   * What a claim the task caused is matched against: the task's writes, by id, and their
   * valid-froms.
   *
   * @param writes the task's records, by id
   * @param validFroms the valid-from instants of the task's records
   */
  record TaskCauses(Map<String, MemoryRecord> writes, Set<Instant> validFroms) {}

  /**
   * Whether a claim on an earlier belief was caused by a task write: a supersession or
   * contradiction, citing a cause, that either
   *
   * <ul>
   *   <li>is at the valid-from of one of the task's writes, as admission closes a belief a write
   *       replaces. Matched on the claim's instant and reason rather than the cause's content hash,
   *       which covers metadata and so moves when the task write is itself superseded (review B1);
   *       or
   *   <li>is the claim that made {@code record} name a task write under {@link
   *       MemoryStore#SUPERSEDED_BY_KEY}, whatever its instant (#535): a duplicate merge, dreamed
   *       or by compaction, retires a copy in favour of the task's write as of the pass when the
   *       write does not begin later than the copy. That claim is the latest supersession or
   *       contradiction recorded since the task write was, since every later one moves the pointer.
   * </ul>
   */
  static boolean causedByTask(MemoryRecord record, InvalidationClaim claim, TaskCauses causes) {
    if (!isReplacement(claim)) {
      return false;
    }
    return causes.validFroms().contains(claim.at())
        || pointerClaim(record, causes).map(claim::equals).orElse(false);
  }

  private static boolean isReplacement(InvalidationClaim claim) {
    return claim.causeContentHash().isPresent()
        && (claim.reason() == InvalidationReason.CONTRADICTED
            || claim.reason() == InvalidationReason.SUPERSEDED);
  }

  /**
   * The claim that pointed {@code record} at a task write under {@link
   * MemoryStore#SUPERSEDED_BY_KEY}: the latest supersession or contradiction recorded at or after
   * that write was. Empty when the record names no task write.
   */
  private static Optional<InvalidationClaim> pointerClaim(MemoryRecord record, TaskCauses causes) {
    var write = causes.writes().get(record.metadata().get(MemoryStore.SUPERSEDED_BY_KEY));
    if (write == null) {
      return Optional.empty();
    }
    var written = write.validity().recordedAt();
    return record.validity().invalidations().stream()
        .filter(TaskRevertPlan::isReplacement)
        .filter(claim -> !claim.recordedAt().isBefore(written))
        .max(
            Comparator.comparing(InvalidationClaim::recordedAt)
                .thenComparing(InvalidationClaim::at));
  }

  /**
   * The task write that bounded {@code record} (#491): a record the task did not write, naming no
   * replacement, closed by a supersession or contradiction at a task write's valid-from and
   * recorded after that write. This is admission's history bound: a late write valid from before
   * the task's write is closed where the task's write begins. Empty when there is none.
   */
  static Optional<MemoryRecord> boundingTaskWrite(MemoryRecord record, TaskCauses causes) {
    if (causes.writes().containsKey(record.id())
        || record.metadata().containsKey(MemoryStore.SUPERSEDED_BY_KEY)) {
      return Optional.empty();
    }
    for (var claim : record.validity().invalidations()) {
      if (!isReplacement(claim)) {
        continue;
      }
      var bounding =
          causes.writes().values().stream()
              .filter(w -> w.validity().validFrom().equals(claim.at()))
              .filter(w -> !claim.recordedAt().isBefore(w.validity().recordedAt()))
              .filter(w -> record.validity().recordedAt().isAfter(w.validity().recordedAt()))
              .sorted(
                  Comparator.comparing(
                          (MemoryRecord w) ->
                              !w.contentHash().equals(claim.causeContentHash().orElseThrow()))
                      .thenComparing(MemoryRecord::id))
              .findFirst();
      if (bounding.isPresent()) {
        return bounding;
      }
    }
    return Optional.empty();
  }

  /** The claims on {@code record} the task's writes did not cause. */
  static List<InvalidationClaim> claimsNotCausedByTask(MemoryRecord record, TaskCauses causes) {
    return record.validity().invalidations().stream()
        .filter(claim -> !causedByTask(record, claim, causes))
        .toList();
  }

  /**
   * The task's records among {@code records}. A version an un-fold reinstated is the task's when
   * the write it reinstates is ({@link #authorOf}, #554): it inherits that write's writer and
   * window, so reverting the task retires it.
   */
  static List<MemoryRecord> taskWrites(
      List<MemoryRecord> records, MemoryScope writer, Instant since, Instant until) {
    var byId = new HashMap<String, MemoryRecord>();
    records.forEach(record -> byId.put(record.id(), record));
    return records.stream()
        .filter(record -> !record.metadata().containsKey(TASK_REVERT_KEY))
        .filter(
            record -> {
              var author = authorOf(record, byId);
              return author != null
                  && writtenBy(author, writer)
                  && !author.validity().recordedAt().isBefore(since)
                  && (until == null || author.validity().recordedAt().isBefore(until))
                  && !author.metadata().containsKey(TASK_REVERT_KEY)
                  && !engineAuthored(author);
            })
        .toList();
  }

  /**
   * The write whose authorship {@code record} carries: itself, or, for a version an un-fold
   * reinstated ({@link MemoryStore#UNFOLDED_FROM_KEY}), the write at the start of that chain of
   * reinstatements (#554). Null when the chain names a record not among {@code byId}, or loops.
   */
  static MemoryRecord authorOf(MemoryRecord record, Map<String, MemoryRecord> byId) {
    var cursor = record;
    var seen = new HashSet<String>();
    while (seen.add(cursor.id())) {
      var from = cursor.metadata().get(MemoryStore.UNFOLDED_FROM_KEY);
      if (from == null) {
        return cursor;
      }
      cursor = byId.get(from);
      if (cursor == null) {
        return null;
      }
    }
    return null;
  }

  /** The task's records and their valid-froms: what a claim the task caused is matched against. */
  static TaskCauses taskCauses(
      List<MemoryRecord> records, MemoryScope writer, Instant since, Instant until) {
    var writes = new HashMap<String, MemoryRecord>();
    var validFroms = new HashSet<Instant>();
    for (var write : taskWrites(records, writer, since, until)) {
      writes.put(write.id(), write);
      validFroms.add(write.validity().validFrom());
    }
    // Unmodifiable views, not copies: a lookup by an absent pointer (null) answers null.
    return new TaskCauses(
        java.util.Collections.unmodifiableMap(writes),
        java.util.Collections.unmodifiableSet(validFroms));
  }

  /** The plan over one segment's records, seeing only those {@code visible} admits; reads only. */
  static TaskRevertPlan compute(
      List<MemoryRecord> all,
      MemoryScope writer,
      Instant since,
      Instant until,
      Predicate<MemoryRecord> visible) {
    var records = all.stream().filter(visible).toList();
    var byId = new HashMap<String, MemoryRecord>();
    var reinstated = new HashSet<String>();
    for (var record : records) {
      byId.put(record.id(), record);
      var restores = record.metadata().get(REINSTATES_KEY);
      if (restores != null) {
        reinstated.add(restores);
      }
    }
    var causes = taskCauses(records, writer, since, until);
    var taskWrites = causes.writes();
    var order =
        Comparator.comparing((MemoryRecord r) -> r.validity().recordedAt())
            .thenComparing(MemoryRecord::id);
    var name = writerName(writer);

    var retire = new ArrayList<MemoryRecord>();
    var review = new ArrayList<Held>();
    var left = new ArrayList<Held>();
    for (var write :
        taskWrites.values().stream().filter(TaskRevertPlan::isCurrent).sorted(order).toList()) {
      if (LifecycleMaintenance.isPinned(write)) {
        review.add(
            new Held(
                Held.Kind.PINNED,
                write.id(),
                write.id(),
                Optional.empty(),
                "task write " + write.id() + " is pinned; a pin holds, so a person decides"));
      } else {
        retire.add(write);
      }
    }
    var retiring = new HashSet<String>();
    retire.forEach(r -> retiring.add(r.id()));

    var reinstate = new ArrayList<Reinstatement>();
    // Each earlier belief with the task write that closed it: the one it names as its replacement,
    // or, for a record a task write bounded as history (#491), that write.
    var closedBy = new HashMap<String, MemoryRecord>();
    for (var record : records) {
      if (taskWrites.containsKey(record.id())
          || isCurrent(record)
          || reinstated.contains(record.id())) {
        continue;
      }
      var replacement = taskWrites.get(record.metadata().get(MemoryStore.SUPERSEDED_BY_KEY));
      if (replacement != null) {
        closedBy.put(record.id(), replacement);
      } else {
        boundingTaskWrite(record, causes).ifPresent(w -> closedBy.put(record.id(), w));
      }
    }
    var incumbents =
        records.stream().filter(r -> closedBy.containsKey(r.id())).sorted(order).toList();
    for (var incumbent : incumbents) {
      var taskWrite = closedBy.get(incumbent.id());
      var closedOtherwise = claimsNotCausedByTask(incumbent, causes);
      if (!closedOtherwise.isEmpty()) {
        var claim = closedOtherwise.getFirst();
        left.add(
            new Held(
                Held.Kind.RETRACTED_SINCE,
                incumbent.id(),
                taskWrite.id(),
                Optional.empty(),
                "closed since by a "
                    + claim.reason()
                    + " claim of "
                    + claim.writerId()
                    + ", not by the task"));
        continue;
      }
      var cursor = taskWrite;
      var seen = new HashSet<String>();
      while (seen.add(cursor.id())) {
        if (!taskWrites.containsKey(cursor.id())) {
          var foreign = cursor;
          // A record the task did not write replaced the task's: it is not the task's to undo.
          // What stands in its place after the revert: the head of the chain, unless that is a
          // task write being retired, in which case the foreign record comes back (reinstated).
          var head = currentHead(foreign, byId).map(h -> retiring.contains(h.id()) ? foreign : h);
          review.add(
              head.map(
                      current ->
                          new Held(
                              Held.Kind.SUPERSEDED_SINCE,
                              incumbent.id(),
                              taskWrite.id(),
                              Optional.of(current.id()),
                              "task write "
                                  + taskWrite.id()
                                  + " was superseded since by "
                                  + foreign.id()
                                  + ", which the task did not write",
                              List.copyOf(
                                  new java.util.LinkedHashSet<>(
                                      List.of(
                                          incumbent.id(),
                                          taskWrite.id(),
                                          current.id(),
                                          foreign.id())))))
                  .orElseGet(
                      () ->
                          new Held(
                              Held.Kind.CLOSED_SINCE,
                              incumbent.id(),
                              taskWrite.id(),
                              Optional.empty(),
                              "task write "
                                  + taskWrite.id()
                                  + " was superseded since by "
                                  + foreign.id()
                                  + ", which the task did not write, and nothing is current",
                              List.copyOf(
                                  new java.util.LinkedHashSet<>(
                                      List.of(incumbent.id(), taskWrite.id(), foreign.id()))))));
          break;
        }
        if (isCurrent(cursor)) {
          if (retiring.contains(cursor.id())) {
            reinstate.add(new Reinstatement(incumbent.id(), taskWrite.id()));
          } else {
            left.add(
                new Held(
                    Held.Kind.PINNED,
                    incumbent.id(),
                    cursor.id(),
                    Optional.of(cursor.id()),
                    "the task write that replaced it, " + cursor.id() + ", is pinned"));
          }
          break;
        }
        var next = byId.get(cursor.metadata().get(MemoryStore.SUPERSEDED_BY_KEY));
        if (next == null) {
          if (closedByWriter(cursor, name, since)) {
            reinstate.add(new Reinstatement(incumbent.id(), taskWrite.id()));
          } else {
            review.add(
                new Held(
                    Held.Kind.CLOSED_SINCE,
                    incumbent.id(),
                    taskWrite.id(),
                    Optional.empty(),
                    "task write "
                        + cursor.id()
                        + " was closed since by something other than the task,"
                        + " and nothing replaces it",
                    List.copyOf(
                        new java.util.LinkedHashSet<>(
                            List.of(incumbent.id(), taskWrite.id(), cursor.id())))));
          }
          break;
        }
        cursor = next;
      }
    }

    var retireIds = retire.stream().map(MemoryRecord::id).toList();
    return new TaskRevertPlan(
        writer,
        since,
        Optional.ofNullable(until),
        retireIds,
        reinstate,
        review,
        left,
        fingerprintOf(writer, since, until, retireIds, reinstate, review, left, byId));
  }

  /** Whether every claim that closed {@code record} is its writer's own, made in the window. */
  private static boolean closedByWriter(MemoryRecord record, String name, Instant since) {
    var claims = record.validity().invalidations();
    return !claims.isEmpty()
        && claims.stream()
            .allMatch(c -> c.writerId().equals(name) && !c.recordedAt().isBefore(since));
  }

  /** The current record at the end of {@code from}'s supersession chain, if any. */
  private static Optional<MemoryRecord> currentHead(
      MemoryRecord from, Map<String, MemoryRecord> byId) {
    var cursor = from;
    var seen = new HashSet<String>();
    while (cursor != null && seen.add(cursor.id())) {
      if (isCurrent(cursor)) {
        return Optional.of(cursor);
      }
      cursor = byId.get(cursor.metadata().get(MemoryStore.SUPERSEDED_BY_KEY));
    }
    return Optional.empty();
  }

  /** Every record the plan names, at the state it was read in. */
  private static String fingerprintOf(
      MemoryScope writer,
      Instant since,
      Instant until,
      List<String> retire,
      List<Reinstatement> reinstate,
      List<Held> review,
      List<Held> left,
      Map<String, MemoryRecord> byId) {
    var text =
        new StringBuilder(describe(writer)).append('|').append(since).append('|').append(until);
    var ids = new TreeSet<String>();
    for (var id : retire) {
      text.append("|R").append(id);
      ids.add(id);
    }
    for (var r : reinstate) {
      text.append("|I").append(r.incumbentId()).append('>').append(r.supersededBy());
      ids.add(r.incumbentId());
      ids.add(r.supersededBy());
    }
    for (var list : List.of(review, left)) {
      for (var h : list) {
        text.append("|H")
            .append(h.kind())
            .append(h.recordId())
            .append('>')
            .append(h.taskWriteId())
            .append('>')
            .append(h.currentId().orElse(""));
        ids.add(h.recordId());
        ids.add(h.taskWriteId());
        h.currentId().ifPresent(ids::add);
      }
    }
    for (var id : ids) {
      var record = byId.get(id);
      text.append('|')
          .append(id)
          .append(':')
          .append(record.contentHash())
          .append(':')
          .append(record.validity().invalidations().size())
          .append(':')
          .append(record.validity().expiredAt());
    }
    try {
      var digest = MessageDigest.getInstance("SHA-256");
      return HexFormat.of()
          .formatHex(digest.digest(text.toString().getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }
}
