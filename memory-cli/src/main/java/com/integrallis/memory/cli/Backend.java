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
package com.integrallis.memory.cli;

import com.integrallis.memory.api.admission.AdmissionJournal;
import com.integrallis.memory.api.provenance.WriteAuthority;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.SortedMap;

/**
 * Where the CLI's commands are carried out: an embedded store in this process, or a memory-server
 * over HTTP. Every command is written against this interface, so a command behaves the same in both
 * modes and the parity suite can run each one against both.
 *
 * <p>Phase C0 of #128 defined the interface with {@link #reported()}; C1 adds the memory verbs.
 * Each operation acts as the settings' principal, in that principal's own segment. Point-in-time
 * selection, listing filters and the history and blame views are computed by the commands from what
 * these operations return, so that logic exists once and cannot differ between the modes.
 */
public interface Backend extends AutoCloseable {

  /** {@code embedded} or {@code remote}. */
  String mode();

  /** The store directory or the server URL. */
  String location();

  /**
   * What the backend reports about itself, read from the backend rather than from the settings that
   * selected it: a server answers from its own {@code /api/v1/config}; the embedded backend from
   * the store directory. Keys shared by both modes ({@code build}, {@code persistence}) mean the
   * same thing in each.
   *
   * @return the reported settings, sorted by key
   * @throws CliException when the backend cannot be reached or refuses
   */
  SortedMap<String, String> reported();

  /**
   * Stores a memory through admission.
   *
   * @return the admission decision's name and the memory it left in place
   * @throws CliException refused (3) when the write policy refuses the authority
   */
  Written remember(Remember request);

  /**
   * Recalls what the principal may see.
   *
   * @return the memories, best first
   */
  List<CliRecord> recall(Recall request);

  /**
   * Recalls as {@link #recall}, each memory with its {@code explain} (#71): what each signal
   * contributed to its rank, as REST's search with {@code explain: true} reports it.
   *
   * @return the memories, best first, each with its explanation
   */
  List<Explained> recallExplained(Recall request);

  /**
   * A recalled memory and its {@code explain}: {@code signals} (each ranking that placed it, then
   * {@code fusion}, as {@code {rank, score}}) and {@code window} when the query named one.
   *
   * @param record the memory
   * @param explain its explanation
   */
  record Explained(CliRecord record, Map<String, Object> explain) {
    public Explained {
      Objects.requireNonNull(record, "record");
      explain = java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(explain));
    }
  }

  /** One version by id, if the principal's segment holds it. */
  Optional<CliRecord> get(String id);

  /** Every version of the memory {@code id} belongs to, oldest first; empty when there is none. */
  List<CliRecord> versions(String id);

  /**
   * The segment's memories, every version, oldest first; with {@code since}, those whose
   * transaction time moved at or after it.
   */
  List<CliRecord> records(Optional<Instant> since);

  /**
   * Replaces a memory with a new version.
   *
   * @return the decision's name and the version now current
   * @throws CliException not found (6) when there is no such memory
   */
  Written update(String id, String text, WriteAuthority authority, Optional<String> ifMatch);

  /**
   * Closes a memory's valid time as retracted; nothing is deleted.
   *
   * @return the retracted version
   * @throws CliException not found (6) when there is no such memory
   */
  CliRecord retract(String id, Optional<String> ifMatch);

  /** The segment's journal as the principal may read it; empty when no journal is kept. */
  Optional<List<AdmissionJournal.Entry>> journal();

  /**
   * Opens a task scope (#292), or a child of {@code request.parent()}.
   *
   * @throws CliException not found (6) when the parent is not an open task
   */
  TaskBegun beginTask(TaskBegin request);

  /**
   * Stages a note in an open task.
   *
   * @throws CliException not found (6) when no open task has that id
   */
  TaskNoted noteTask(String taskId, String text, String type);

  /**
   * Reports a task's outcome and settles it.
   *
   * @throws CliException not found (6) when no open task has that id
   */
  TaskEnded endTask(TaskEnd request);

  /**
   * A task's state, read without changing it: open or settled, its notes, its children and its
   * outcome.
   *
   * @throws CliException not found (6) when no task has that id, it expired unsettled, or it
   *     settled longer ago than settlements are reported
   */
  TaskStatusView taskStatus(String taskId);

  /**
   * A task's status in both modes, the fields of the library's {@code TaskStatus}; absent values
   * are null.
   */
  record TaskStatusView(
      String taskId,
      String parentTaskId,
      String state,
      int staged,
      List<java.util.Map<String, Object>> children,
      String outcome,
      String settlement,
      String reason) {

    public TaskStatusView {
      children = List.copyOf(children);
    }

    /** One child, in the order every output format writes it. */
    static java.util.Map<String, Object> child(String taskId, String state, String outcome) {
      var map = new java.util.LinkedHashMap<String, Object>();
      map.put("taskId", taskId);
      map.put("state", state);
      map.put("outcome", outcome);
      return map;
    }

    /** The fields in order, as every output format writes them. */
    java.util.Map<String, Object> fields() {
      var map = new java.util.LinkedHashMap<String, Object>();
      map.put("taskId", taskId);
      map.put("parentTaskId", parentTaskId);
      map.put("state", state);
      map.put("staged", staged);
      map.put("children", children);
      map.put("outcome", outcome);
      map.put("settlement", settlement);
      map.put("reason", reason);
      return map;
    }
  }

  /**
   * A task to open.
   *
   * @param parent the open task to nest it in, if any
   * @param contextQuery what to recall once, at open, if anything
   * @param contextLimit how many memories that recall returns at most
   * @param onUnsettled {@code DISCARD} or {@code PROMOTE}, if not the default
   */
  record TaskBegin(
      Optional<String> parent,
      Optional<String> contextQuery,
      int contextLimit,
      Optional<String> onUnsettled) {
    public TaskBegin {
      Objects.requireNonNull(parent, "parent");
      Objects.requireNonNull(contextQuery, "contextQuery");
      Objects.requireNonNull(onUnsettled, "onUnsettled");
    }
  }

  /**
   * An opened task.
   *
   * @param id the task id
   * @param parent the task it was opened under, if any
   * @param context what was recalled for it at open, best first
   */
  record TaskBegun(String id, Optional<String> parent, List<CliRecord> context) {
    public TaskBegun {
      context = List.copyOf(context);
    }
  }

  /**
   * A staged note.
   *
   * @param taskId the task
   * @param noteId the note's id
   * @param staged how many notes the task now holds
   */
  record TaskNoted(String taskId, String noteId, int staged) {}

  /**
   * A task's end.
   *
   * @param taskId the task
   * @param outcome {@code succeeded} or {@code failed}, or empty to settle with no outcome
   * @param reason why it failed, if given
   * @param authority who reported a success; present exactly when the outcome is succeeded
   * @param command the check that was run, declared
   * @param exitCode that check's exit code, declared
   * @param reportHash a hash of the check's report, declared
   */
  record TaskEnd(
      String taskId,
      Optional<String> outcome,
      Optional<String> reason,
      Optional<WriteAuthority> authority,
      Optional<String> command,
      Optional<Integer> exitCode,
      Optional<String> reportHash) {
    public TaskEnd {
      Objects.requireNonNull(taskId, "taskId");
      Objects.requireNonNull(outcome, "outcome");
      Objects.requireNonNull(reason, "reason");
      Objects.requireNonNull(authority, "authority");
      Objects.requireNonNull(command, "command");
      Objects.requireNonNull(exitCode, "exitCode");
      Objects.requireNonNull(reportHash, "reportHash");
    }
  }

  /**
   * What settling a task did, the fields of the library's {@code TaskResult} in both modes; absent
   * values are null.
   */
  record TaskEnded(
      String taskId,
      String parentTaskId,
      String outcome,
      String settlement,
      int staged,
      int promoted,
      int duplicates,
      int refused,
      int leftStanding,
      int queuedForReview,
      int merged,
      int discarded,
      String authority,
      boolean outcomeGate,
      boolean gateRefused,
      String reason) {

    /** The fields in order, as every output format writes them. */
    java.util.Map<String, Object> fields() {
      var map = new java.util.LinkedHashMap<String, Object>();
      map.put("taskId", taskId);
      map.put("parentTaskId", parentTaskId);
      map.put("outcome", outcome);
      map.put("settlement", settlement);
      map.put("staged", staged);
      map.put("promoted", promoted);
      map.put("duplicates", duplicates);
      map.put("refused", refused);
      map.put("leftStanding", leftStanding);
      map.put("queuedForReview", queuedForReview);
      map.put("merged", merged);
      map.put("discarded", discarded);
      map.put("authority", authority);
      map.put("outcomeGate", outcomeGate);
      map.put("gateRefused", gateRefused);
      map.put("reason", reason);
      return map;
    }
  }

  // ------------------------------------------------------------------ OKF interchange (#19, #20)

  /**
   * The principal's segment as an OKF v0.2 bundle, as the principal may read it: relative path to
   * text, in path order.
   */
  SortedMap<String, String> exportOkf();

  /**
   * Imports the OKF bundle in the directory {@code bundle} into the principal's own scope: every
   * concept is admitted with the authority {@code IMPORT}, through deduplication, contradiction and
   * the write policy.
   *
   * @return the import report's fields ({@code OkfImport.Report.fields()})
   * @throws CliException refused (3) when the write policy does not admit {@code IMPORT}
   */
  java.util.Map<String, Object> importOkf(java.nio.file.Path bundle);

  // ------------------------------------------------------------------ projection (#15)

  /**
   * Syncs the projection directory {@code dir} with the principal's scope (#15): every change made
   * to its files since they were rendered becomes an admission with the authority {@code FILE_EDIT}
   * and the file's path as writer, and the directory is rendered again as the principal may read
   * the scope. A directory not yet rendered (absent or empty) is rendered.
   *
   * @param allowMassRetract confirms a sync retracting more than the server's unconfirmed bound
   *     ({@code allowMassRetract} on {@code POST /api/v1/projection/sync}, #623); the embedded
   *     store has no such bound and ignores it
   * @return {@code changes}, one map per changed file ({@code path}, {@code recordId}, {@code
   *     kind}, {@code detail}), in path order
   * @throws CliException conflict (4) when the server's write path is off, the server refuses a
   *     mass retraction, or {@code dir} holds files a projection does not
   */
  java.util.Map<String, Object> syncProjection(java.nio.file.Path dir, boolean allowMassRetract);

  // ------------------------------------------------------------------ scoped forget (#85)

  /**
   * What a scoped forget selects; at least one condition is given.
   *
   * @param type the memory type
   * @param predicate the claim predicate, as stored
   * @param from recorded at or after
   * @param to recorded at or before
   * @param query what recall answers for this text (#85)
   * @param limit how many of recall's answers the query takes; empty for the server's default
   */
  record ForgetQuery(
      Optional<String> type,
      Optional<String> predicate,
      Optional<Instant> from,
      Optional<Instant> to,
      Optional<String> query,
      Optional<Integer> limit) {
    public ForgetQuery {
      Objects.requireNonNull(type, "type");
      Objects.requireNonNull(predicate, "predicate");
      Objects.requireNonNull(from, "from");
      Objects.requireNonNull(to, "to");
      Objects.requireNonNull(query, "query");
      Objects.requireNonNull(limit, "limit");
    }

    /** A selector without a query. */
    public ForgetQuery(
        Optional<String> type,
        Optional<String> predicate,
        Optional<Instant> from,
        Optional<Instant> to) {
      this(type, predicate, from, to, Optional.empty(), Optional.empty());
    }
  }

  /**
   * A forget's dry run in the user's segment: nothing is retired. The fields of the library's
   * {@code ForgetPreview}: {@code previewId}, {@code selector}, {@code ids}, {@code total}, {@code
   * state}, {@code at}, {@code derived}.
   */
  java.util.Map<String, Object> forgetPreview(ForgetQuery query);

  /**
   * Applies a dry run this backend took: retires the listed ids, or {@code ids} of them, and
   * answers the fields of the library's {@code ForgetCertificate}: {@code previewId}, {@code
   * selector}, {@code authority}, {@code issuedBy}, {@code reason}, {@code state}, {@code
   * forgotten}, {@code at}, {@code derived}.
   *
   * @throws CliException conflict (4) when the segment moved since the dry run; refused (3) when
   *     the write policy does not let the authority supersede
   */
  java.util.Map<String, Object> forgetApply(
      String previewId,
      Optional<List<String>> ids,
      WriteAuthority authority,
      Optional<String> reason);

  /** A forget preview's fields in order, the same in both modes. */
  static java.util.Map<String, Object> previewFields(
      String previewId,
      String selector,
      List<String> ids,
      int total,
      String state,
      String at,
      List<String> derived) {
    var map = new java.util.LinkedHashMap<String, Object>();
    map.put("previewId", previewId);
    map.put("selector", selector);
    map.put("ids", List.copyOf(ids));
    map.put("total", total);
    map.put("state", state);
    map.put("at", at);
    map.put("derived", List.copyOf(derived));
    return map;
  }

  /** A forget certificate's fields in order, the same in both modes. */
  static java.util.Map<String, Object> certificateFields(
      String previewId,
      String selector,
      String authority,
      String issuedBy,
      String reason,
      String state,
      List<String> forgotten,
      String at,
      List<String> derived) {
    var map = new java.util.LinkedHashMap<String, Object>();
    map.put("previewId", previewId);
    map.put("selector", selector);
    map.put("authority", authority);
    map.put("issuedBy", issuedBy);
    map.put("reason", reason);
    map.put("state", state);
    map.put("forgotten", List.copyOf(forgotten));
    map.put("at", at);
    map.put("derived", List.copyOf(derived));
    return map;
  }

  // ------------------------------------------------------------------ erasure (#317)

  /**
   * A segment erasure, as memory-server's {@code POST /api/v1/admin/erasure} takes it.
   *
   * @param requestId the erasure request being fulfilled, from the privacy process
   * @param issuedBy who is performing it
   * @param confirmSegment must equal {@code tenant/user}, restated by hand
   * @param dryRun report the scope without erasing
   */
  record Erase(String requestId, String issuedBy, String confirmSegment, boolean dryRun) {
    public Erase {
      Objects.requireNonNull(requestId, "requestId");
      Objects.requireNonNull(issuedBy, "issuedBy");
      Objects.requireNonNull(confirmSegment, "confirmSegment");
    }
  }

  /**
   * Erases the user's whole segment, removing its bytes, or reports what would go. Disabled unless
   * the backend enabled it, and authorised by an erasure authority that denies by default.
   *
   * @return the fields memory-server's erasure route answers with
   * @throws CliException not found (6) when erasure is disabled; refused (3) when the authority
   *     denies it; conflict (4) when the request id already erased another segment
   */
  java.util.Map<String, Object> erase(Erase request);

  /**
   * Where the user's erasure made under {@code requestId} stands: {@code PENDING} until its bytes
   * are purged, then {@code PURGED}. Gated as the erasure is.
   *
   * @return the fields memory-server's erasure status route answers with
   * @throws CliException not found (6) when erasure is disabled, the authority refuses, or there is
   *     no such erasure of this segment (the three are not told apart, as on the server)
   */
  java.util.Map<String, Object> erasureStatus(String requestId);

  @Override
  void close();

  /**
   * What a write did.
   *
   * @param decision the admission decision's name, such as ADMITTED or EXACT_DUPLICATE
   * @param record the version the write left in place
   */
  record Written(String decision, CliRecord record) {}

  /**
   * A memory to store.
   *
   * @param text the content
   * @param type the memory type
   * @param authority the write authority it carries
   * @param validFrom when it became true, if not now
   * @param subject the claim's subject, given with a predicate
   * @param predicate the claim's relation, given with a subject
   */
  record Remember(
      String text,
      String type,
      WriteAuthority authority,
      Optional<Instant> validFrom,
      Optional<String> subject,
      Optional<String> predicate) {
    public Remember {
      Objects.requireNonNull(text, "text");
      Objects.requireNonNull(type, "type");
      Objects.requireNonNull(authority, "authority");
      Objects.requireNonNull(validFrom, "validFrom");
      Objects.requireNonNull(subject, "subject");
      Objects.requireNonNull(predicate, "predicate");
    }
  }

  /**
   * A recall.
   *
   * @param query the query text
   * @param k how many to return
   * @param asOf valid time, if not now
   * @param knownAt transaction time, if not now
   * @param type the memory type to narrow to, if any
   * @param touch whether the recall records each read
   */
  record Recall(
      String query,
      int k,
      Optional<Instant> asOf,
      Optional<Instant> knownAt,
      Optional<String> type,
      boolean touch) {
    public Recall {
      Objects.requireNonNull(query, "query");
      Objects.requireNonNull(asOf, "asOf");
      Objects.requireNonNull(knownAt, "knownAt");
      Objects.requireNonNull(type, "type");
    }
  }

  /**
   * The backend the invocation's settings select.
   *
   * @param invocation the invocation: its resolved settings, its environment (the embedder, the
   *     store policy, the token) and {@code --insecure-token}
   * @return the backend; the caller closes it
   */
  static Backend open(Invocation invocation) {
    var settings = invocation.settings();
    var env = invocation.env();
    return switch (settings.mode()) {
      case "embedded" -> new EmbeddedBackend(settings, env);
      case "remote" -> new RemoteBackend(settings, env, invocation.flags().insecureToken());
      default -> throw new IllegalStateException("unknown mode " + settings.mode());
    };
  }
}
