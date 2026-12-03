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

/**
 * What reverting one task's direct writes would do (#293), computed without writing anything: the
 * dry run that {@link MemoryStore#applyTaskRevert} is bound to by its {@link #fingerprint()}.
 *
 * <p>A task is named by its <b>writer</b> and the instant it started. The writer is a scope's agent
 * (no agent: the user writing directly) and, when the scope names one, its session; a record is the
 * task's when its own scope has that agent (and session) and it was recorded at or after {@code
 * since}. Records a revert wrote or retired carry {@link #TASK_REVERT_KEY} and are never the
 * task's, which is what makes a second revert a no-op.
 *
 * <ul>
 *   <li>{@link #retire()}: the task's records still current, oldest first. Applying retires each by
 *       a RETRACTED claim at its own valid-from, recorded at the revert: as known now it never
 *       held, while a query as of earlier knowledge still finds it, which is what was believed
 *       then.
 *   <li>{@link #reinstate()}: each earlier belief a task write superseded, when every record that
 *       has superseded it since is the task's. Applying writes it again as a new version (its own
 *       content, metadata and valid-from, without the task's claims), never reopening the original.
 *   <li>{@link #review()}: each earlier belief a task write superseded where something other than
 *       the task has changed it since (another writer superseded the task's write, or it was closed
 *       without a successor). Reinstating it would overrule that change, so it is not a silent
 *       choice: applying writes the earlier belief as a held version, not recalled, and queues a
 *       review item (CONFLICT against the current belief, or INFERRED when nothing is current).
 * </ul>
 *
 * @param writer the task's writer: segment, agent, and optionally session
 * @param since inclusive lower bound on the task's records' recordedAt
 * @param retire the ids to retire
 * @param reinstate the beliefs to restore
 * @param review the beliefs to hold for review
 * @param fingerprint what the plan read: an apply against a segment that has moved is refused
 */
public record TaskRevertPlan(
    MemoryScope writer,
    Instant since,
    List<String> retire,
    List<Reinstatement> reinstate,
    List<Held> review,
    String fingerprint) {

  /**
   * Metadata stamped on every record a revert retires or writes, with the revert's id: neither is a
   * task write a later revert could select.
   */
  public static final String TASK_REVERT_KEY = "taskRevert";

  /** Metadata on a version a revert wrote: the id of the earlier belief it restores. */
  public static final String REINSTATES_KEY = "reinstates";

  /**
   * An earlier belief to restore.
   *
   * @param incumbentId the record a task write superseded
   * @param supersededBy the task write that superseded it
   */
  public record Reinstatement(String incumbentId, String supersededBy) {}

  /**
   * An earlier belief held for review rather than restored.
   *
   * @param incumbentId the record a task write superseded
   * @param taskWriteId that task write
   * @param currentId what is current in its place now, written by someone other than the task;
   *     empty when nothing is
   * @param reason why it is not restored silently
   */
  public record Held(
      String incumbentId, String taskWriteId, Optional<String> currentId, String reason) {}

  /**
   * What an apply did.
   *
   * @param revertId the id every journal line and marker of this revert carries
   * @param retired the task's records retired
   * @param reinstated each restored belief: the original's id and its new version's
   * @param reviewItems the review items queued for held beliefs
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

  /** The scope's write policy does not let this authority revert a task; nothing was reverted. */
  public static final class RefusedException extends IllegalStateException {
    private static final long serialVersionUID = 1L;

    RefusedException(String reason) {
      super(reason);
    }
  }

  public TaskRevertPlan {
    Objects.requireNonNull(writer, "writer");
    Objects.requireNonNull(since, "since");
    retire = List.copyOf(retire);
    reinstate = List.copyOf(reinstate);
    review = List.copyOf(review);
    Objects.requireNonNull(fingerprint, "fingerprint");
  }

  /** Whether applying would change nothing. */
  public boolean isEmpty() {
    return retire.isEmpty() && reinstate.isEmpty() && review.isEmpty();
  }

  /** The id an apply of this plan journals and stamps. */
  String revertId() {
    return "task-revert-" + fingerprint.substring(0, 16);
  }

  /** The plan for a person: what would be retired, restored and held, and that nothing changed. */
  public String render() {
    var out = new StringBuilder();
    out.append("Task revert (dry run) of writer ")
        .append(describe(writer))
        .append(" since ")
        .append(since)
        .append(": ");
    if (isEmpty()) {
      return out.append("nothing to revert.").toString();
    }
    out.append(retire.size())
        .append(" to retire, ")
        .append(reinstate.size())
        .append(" to reinstate, ")
        .append(review.size())
        .append(" for review.");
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
      out.append("\n  review ").append(h.incumbentId()).append(": ").append(h.reason());
    }
    return out.toString();
  }

  private static String describe(MemoryScope writer) {
    return writer.segmentKey()
        + "/"
        + writer.agentId().orElse("(user)")
        + writer.sessionId().map(s -> "/" + s).orElse("");
  }

  /** Whether {@code record} was written by {@code writer}: same agent, and session when named. */
  static boolean writtenBy(MemoryRecord record, MemoryScope writer) {
    return record.scope().agentId().equals(writer.agentId())
        && (writer.sessionId().isEmpty() || record.scope().sessionId().equals(writer.sessionId()));
  }

  private static boolean isCurrent(MemoryRecord record) {
    return record.validity().isOpenValidity() && record.validity().isCurrentRecord();
  }

  /** The plan over one segment's records; reads only. */
  static TaskRevertPlan compute(List<MemoryRecord> records, MemoryScope writer, Instant since) {
    var byId = new HashMap<String, MemoryRecord>();
    var reinstated = new HashSet<String>();
    for (var record : records) {
      byId.put(record.id(), record);
      var restores = record.metadata().get(REINSTATES_KEY);
      if (restores != null) {
        reinstated.add(restores);
      }
    }
    var taskWrites = new HashMap<String, MemoryRecord>();
    for (var record : records) {
      if (writtenBy(record, writer)
          && !record.validity().recordedAt().isBefore(since)
          && !record.metadata().containsKey(TASK_REVERT_KEY)) {
        taskWrites.put(record.id(), record);
      }
    }
    var order =
        Comparator.comparing((MemoryRecord r) -> r.validity().recordedAt())
            .thenComparing(MemoryRecord::id);
    var retire =
        taskWrites.values().stream().filter(TaskRevertPlan::isCurrent).sorted(order).toList();

    var reinstate = new ArrayList<Reinstatement>();
    var review = new ArrayList<Held>();
    var incumbents =
        records.stream()
            .filter(r -> !taskWrites.containsKey(r.id()))
            .filter(r -> !isCurrent(r))
            .filter(r -> taskWrites.containsKey(r.metadata().get(MemoryStore.SUPERSEDED_BY_KEY)))
            .filter(r -> !reinstated.contains(r.id()))
            .sorted(order)
            .toList();
    for (var incumbent : incumbents) {
      var taskWrite = taskWrites.get(incumbent.metadata().get(MemoryStore.SUPERSEDED_BY_KEY));
      // Follow the supersession chain from the task's write while it stays the task's: a current
      // task write at its end is retired by this revert, so the belief comes back.
      var cursor = taskWrite;
      var seen = new HashSet<String>();
      while (seen.add(cursor.id())) {
        if (isCurrent(cursor)) {
          if (taskWrites.containsKey(cursor.id())) {
            reinstate.add(new Reinstatement(incumbent.id(), taskWrite.id()));
          } else {
            review.add(
                new Held(
                    incumbent.id(),
                    taskWrite.id(),
                    Optional.of(cursor.id()),
                    "task write "
                        + taskWrite.id()
                        + " was superseded since by "
                        + cursor.id()
                        + ", which the task did not write"));
          }
          break;
        }
        var next = byId.get(cursor.metadata().get(MemoryStore.SUPERSEDED_BY_KEY));
        if (next == null) {
          review.add(
              new Held(
                  incumbent.id(),
                  taskWrite.id(),
                  Optional.empty(),
                  "task write "
                      + taskWrite.id()
                      + " was closed since"
                      + (cursor == taskWrite ? "" : " (last by " + cursor.id() + ")")
                      + " and nothing replaces it"));
          break;
        }
        cursor = next;
      }
    }

    var retireIds = retire.stream().map(MemoryRecord::id).toList();
    return new TaskRevertPlan(
        writer,
        since,
        retireIds,
        reinstate,
        review,
        fingerprintOf(writer, since, retire, reinstate, review, byId));
  }

  /** Every record the plan names, at the state it was read in. */
  private static String fingerprintOf(
      MemoryScope writer,
      Instant since,
      List<MemoryRecord> retire,
      List<Reinstatement> reinstate,
      List<Held> review,
      Map<String, MemoryRecord> byId) {
    var text = new StringBuilder(describe(writer)).append('|').append(since);
    var named = new ArrayList<String>();
    retire.forEach(r -> named.add("R" + r.id()));
    reinstate.forEach(r -> named.add("I" + r.incumbentId() + ">" + r.supersededBy()));
    review.forEach(
        h -> named.add("H" + h.incumbentId() + ">" + h.taskWriteId() + ">" + h.currentId()));
    for (var entry : named) {
      text.append('|').append(entry);
    }
    var ids = new java.util.TreeSet<String>();
    retire.forEach(r -> ids.add(r.id()));
    reinstate.forEach(
        r -> {
          ids.add(r.incumbentId());
          ids.add(r.supersededBy());
        });
    review.forEach(
        h -> {
          ids.add(h.incumbentId());
          ids.add(h.taskWriteId());
          h.currentId().ifPresent(ids::add);
        });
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
