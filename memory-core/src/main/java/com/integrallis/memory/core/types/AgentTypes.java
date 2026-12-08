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
package com.integrallis.memory.core.types;

import com.integrallis.memory.api.model.MemoryRecord;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;

/**
 * The four agent types (#40) — {@code task}, {@code skill}, {@code decision} and {@code identity} —
 * and what their typed views share.
 *
 * <p>The types themselves are data: their lifecycle and policy are declared in a TSV file read by
 * {@link com.integrallis.memory.api.types.VerticalTypes} ({@code
 * memory-server/src/main/resources/examples/agent-types.tsv}), so a deployment registers them
 * without Java. What this package adds is the meaning of each type's metadata and the queries over
 * it: {@link TaskGraph}, {@link SkillIndex}, {@link DecisionLog} and {@link IdentityProfile}. Each
 * is a view assembled from the records believed at an instant, never a second store, in the manner
 * of {@code ClaimGraph}: there is nothing to keep in step, and asking as of an earlier instant
 * answers as of then.
 *
 * <p>Every type-specific field is an ordinary metadata entry, so it renders to the projection under
 * {@code memory.metadata} and is covered by the content hash; no projection key is added for any
 * type ({@code docs/projection-format.md}, "Agent types in memory.metadata").
 *
 * <p>A view never drops a record silently. Whatever it cannot read is returned as a {@link
 * Problem}, because a board that quietly omitted a malformed task would read as "nothing to do"
 * when the truth is "something could not be read".
 */
public final class AgentTypes {

  /** Type id of a unit of work with dependency edges. */
  public static final String TASK = "task";

  /** Type id of a procedure retrieved by its trigger. */
  public static final String SKILL = "skill";

  /** Type id of an entry in a decision log. */
  public static final String DECISION = "decision";

  /** Type id of a slow-changing statement about who the user is, validated before use. */
  public static final String IDENTITY = "identity";

  /**
   * The suffix the projection write path gives a new reading of an edited file, {@code <base
   * id>--<12 hex digits>} ({@code docs/projection-format.md}, "Writing back").
   */
  private static final Pattern READING_SUFFIX = Pattern.compile("--[0-9a-f]{12}$");

  private AgentTypes() {}

  /** The four type ids, in declaration order. */
  public static List<String> ids() {
    return List.of(TASK, SKILL, DECISION, IDENTITY);
  }

  /**
   * The metadata keys {@code typeId}'s view reads: the fields a write may set on a record of that
   * type ({@code docs/projection-format.md}, "Agent types in memory.metadata"). Empty for any type
   * that is not one of the four, which has no fields of its own.
   */
  public static List<String> fieldsOf(String typeId) {
    Objects.requireNonNull(typeId, "typeId");
    return switch (typeId) {
      case TASK ->
          List.of(
              TaskGraph.TASK_ID_KEY,
              TaskGraph.PROGRESS_KEY,
              TaskGraph.BLOCKED_BY_KEY,
              TaskGraph.BLOCKS_KEY);
      case SKILL -> List.of(SkillIndex.SKILL_KEY, SkillIndex.TRIGGER_KEY);
      case DECISION -> List.of(DecisionLog.RATIONALE_KEY, DecisionLog.DERIVED_FROM_KEY);
      case IDENTITY -> List.of(IdentityProfile.ASPECT_KEY);
      default -> List.of();
    };
  }

  /**
   * The current key a field written under a key of an earlier release maps to, for one release
   * (#614 item 2): on a task, {@value TaskGraph#LEGACY_PROGRESS_KEY} holding a progress value is
   * {@value TaskGraph#PROGRESS_KEY}. Empty for every other type, key or value.
   */
  public static java.util.Optional<String> currentKeyOf(String typeId, String key, String value) {
    Objects.requireNonNull(typeId, "typeId");
    Objects.requireNonNull(key, "key");
    if (TASK.equals(typeId)
        && TaskGraph.LEGACY_PROGRESS_KEY.equals(key)
        && value != null
        && !value.isBlank()
        && TaskGraph.Status.parse(value).isPresent()) {
      return java.util.Optional.of(TaskGraph.PROGRESS_KEY);
    }
    return java.util.Optional.empty();
  }

  /**
   * {@code metadata} with every field written under an earlier release's key moved to its current
   * key ({@link #currentKeyOf}), unless the current key already holds another value; a field
   * repeating the value its current key holds is dropped. The same map when nothing moves.
   */
  public static java.util.Map<String, String> withCurrentKeys(
      String typeId, java.util.Map<String, String> metadata) {
    java.util.Map<String, String> out = null;
    for (var entry : metadata.entrySet()) {
      var current = currentKeyOf(typeId, entry.getKey(), entry.getValue());
      // Moved when the current key is unset, or dropped when it already holds the same value.
      if (current.isPresent()
          && (!metadata.containsKey(current.get())
              || entry.getValue().strip().equals(metadata.get(current.get()).strip()))) {
        if (out == null) {
          out = new java.util.HashMap<>(metadata);
        }
        out.remove(entry.getKey());
        out.put(current.get(), entry.getValue().strip());
      }
    }
    return out == null ? metadata : out;
  }

  /**
   * Why {@code metadata} is not a record of {@code typeId} its view can read, or empty when it is
   * (#614): a task's {@value TaskGraph#PROGRESS_KEY} must be one of {@link TaskGraph.Status}'s
   * values, and its {@code status}, which on a task is the authored lifecycle (#58), one of {@code
   * AuthoredStatus}'s. A write path checks the metadata it is about to store, after {@link
   * #withCurrentKeys}; a value refused here would otherwise be stored and then reported by the task
   * board as a {@link Problem}. Types with no constrained field answer empty. Only the fields being
   * set are checked: a field whose value is the one {@code previous} (the version this one
   * replaces, or an empty map) already holds is not, so a record stored before a rule existed does
   * not make an update that leaves the field alone fail (review of #643).
   */
  public static java.util.Optional<String> invalidFields(
      String typeId,
      java.util.Map<String, String> metadata,
      java.util.Map<String, String> previous) {
    Objects.requireNonNull(typeId, "typeId");
    Objects.requireNonNull(metadata, "metadata");
    Objects.requireNonNull(previous, "previous");
    if (TASK.equals(typeId)) {
      var progress = metadata.get(TaskGraph.PROGRESS_KEY);
      if (progress != null
          && !progress.equals(previous.get(TaskGraph.PROGRESS_KEY))
          && TaskGraph.Status.parse(progress).isEmpty()) {
        return java.util.Optional.of(
            "a task's "
                + TaskGraph.PROGRESS_KEY
                + " must be open, in-progress or done, got '"
                + progress.strip()
                + "'");
      }
      var status = metadata.get(TaskGraph.LEGACY_PROGRESS_KEY);
      if (status != null
          && !status.equals(previous.get(TaskGraph.LEGACY_PROGRESS_KEY))
          && com.integrallis.memory.api.model.AuthoredStatus.parse(status).isEmpty()) {
        return java.util.Optional.of(
            "a task's status is its authored lifecycle (draft, stable or deprecated), or, for one"
                + " more release, its progress (open, in-progress or done, moved to "
                + TaskGraph.PROGRESS_KEY
                + "); got '"
                + status.strip()
                + "'");
      }
    }
    return java.util.Optional.empty();
  }

  /**
   * Something a view could not read, and why.
   *
   * @param recordId the record the problem is about, or the key when several records share it
   * @param reason a sentence naming what is wrong
   */
  public record Problem(String recordId, String reason) {
    public Problem {
      Objects.requireNonNull(recordId, "recordId");
      Objects.requireNonNull(reason, "reason");
    }
  }

  /** The records of {@code typeId} believed at {@code at}, in id order. */
  static List<MemoryRecord> believed(Collection<MemoryRecord> records, String typeId, Instant at) {
    Objects.requireNonNull(records, "records");
    Objects.requireNonNull(at, "at");
    var out = new ArrayList<MemoryRecord>();
    for (var record : records) {
      if (record.typeId().equals(typeId) && record.validity().isValidAt(at)) {
        out.add(record);
      }
    }
    out.sort(java.util.Comparator.comparing(MemoryRecord::id));
    return out;
  }

  /**
   * The key an entity is known by across its readings: the value under {@code key} when the record
   * carries one, otherwise its id with any write-path reading suffix removed.
   *
   * <p>A supersession gives the new reading a new id, so an edge or a lookup by record id would
   * break the moment a task was marked done. The metadata key survives supersession (the write path
   * copies metadata to the new reading), and the suffix rule covers a record created as a file,
   * which has no metadata at all until someone edits it. The suffix is the write path's ({@code
   * ProjectionWriteBack.READING_SUFFIX}), which also strips it before adding a new one, so the base
   * id holds across any number of edits.
   *
   * @param key the metadata key naming the entity, or null for a type that has none
   */
  static String stableKey(MemoryRecord record, String key) {
    var declared = key == null ? null : record.metadata().get(key);
    if (declared != null && !declared.isBlank()) {
      return declared.strip();
    }
    return READING_SUFFIX.matcher(record.id()).replaceFirst("");
  }

  /** A comma-separated metadata value as a list: trimmed, blanks dropped, duplicates removed. */
  static List<String> list(String value) {
    if (value == null || value.isBlank()) {
      return List.of();
    }
    var out = new LinkedHashSet<String>();
    for (var part : value.split(",")) {
      var trimmed = part.strip();
      if (!trimmed.isEmpty()) {
        out.add(trimmed);
      }
    }
    return List.copyOf(out);
  }

  /** Runs of whitespace, newlines included, as one space: what a one-line index entry needs. */
  static String oneLine(String value) {
    return value.strip().replaceAll("\\s+", " ");
  }
}
